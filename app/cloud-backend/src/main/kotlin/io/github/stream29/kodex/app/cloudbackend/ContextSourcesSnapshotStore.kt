package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.estimateUtf8BytesTokens
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.resolveContextTextBlockOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.utf8ByteLength
import io.github.stream29.kodex.agentstorage.contract.ContextRestrictedReason
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind
import io.github.stream29.kodex.agentstorage.contract.ContextTextBody
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.sanitizeContextInspectionText
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.contract.http.ContextSourceItem
import io.github.stream29.kodex.rpc.contract.http.ContextSourceKind
import io.github.stream29.kodex.rpc.contract.http.ContextSourceMetric
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesCoverage
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesIssue
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesLimits
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesQuery
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesResult
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesSnapshotId
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import java.security.SecureRandom
import java.util.Base64
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

private val SnapshotIdRandom: SecureRandom = SecureRandom()
private val SnapshotIdEncoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
private const val SnapshotIdByteLength: Int = 16
private const val MaxSnapshotIdAttempts: Int = 16
private val DefaultSnapshotCleanupInterval: Duration = 1.minutes

/**
 * Single-slot owner key for A73 temporary in-memory snapshots: at most one snapshot per
 * `(tenant, caller, agent)` on the current API instance.
 */
internal data class ContextSourcesSnapshotOwnerKey(
    val tenantId: TenantId,
    val userId: UserId,
    val agentId: AgentId,
) {
    override fun toString(): String = "ContextSourcesSnapshotOwnerKey(agentId=$agentId)"
}

/**
 * Per-item real environment ownership binding captured at scan time so every subsequent A73 `read`
 * re-verifies that item's live environment ownership and `EnvironmentAction.FilesRead` without
 * requiring unrelated environments to remain online.
 */
internal data class ContextSourceAccessBinding(
    val environmentId: EnvironmentId,
    val owner: ResourceOwner,
) {
    init {
        require(owner != ResourceOwner.Platform) {
            "Context source environment owner must not be Platform."
        }
    }

    override fun toString(): String = "ContextSourceAccessBinding(ownerKind=${owner.safeKindLabel()})"
}

/**
 * Real agent, timeline generation, settings position, runner, and workspace binding associated with
 * one A73 current-sources snapshot. Never persisted or logged with workspace paths.
 */
internal data class ContextSourcesSnapshotBinding(
    val ownerKey: ContextSourcesSnapshotOwnerKey,
    val observedHead: TimelineHead,
    val settingsPosition: HistoryPosition,
    val runner: ContextRunnerKind,
    val cwd: AgentCwd,
) {
    init {
        require(observedHead.headIndex > 0L) {
            "Observed head must be initialized (headIndex > 0): $observedHead."
        }
        require(settingsPosition.commitIndex in 1L..observedHead.headIndex) {
            "Settings position $settingsPosition exceeds observed head ${observedHead.headIndex}."
        }
    }

    val revertClock: RevertClock
        get() = observedHead.revertClock

    override fun toString(): String =
        "ContextSourcesSnapshotBinding(agentId=${ownerKey.agentId}, observedHead=$observedHead, " +
            "settingsPosition=$settingsPosition, runner=$runner)"
}

/**
 * Business-allowlisted payload for one authorized current-workspace source entry.
 *
 * Callers must pass only already-authorized, allowlisted current workspace source fields (`Skill`
 * or `AgentsMd`). [AllowlistedText] is still unconditionally sanitized via
 * [sanitizeContextInspectionText] before UTF-8 measurement, budgeting, or in-memory retention.
 */
internal sealed interface AuthorizedContextSourcePayload {
    data class AllowlistedText(val text: String) : AuthorizedContextSourcePayload {
        override fun toString(): String = "AllowlistedText(length=${text.length})"
    }

    data class Restricted(val reason: ContextRestrictedReason) : AuthorizedContextSourcePayload
}

/** One ordered, authorized current-workspace source entry ready for snapshot retention. */
internal data class AuthorizedContextSourceItem(
    val kind: ContextSourceKind,
    val accessBinding: ContextSourceAccessBinding,
    val payload: AuthorizedContextSourcePayload,
)

/**
 * Complete post-scan, post-pre-publish-verification draft for storing one A73 snapshot.
 *
 * Enforces the A73 manifest invariants and verifies that every source item's environment owner is
 * visible within the snapshot owner's `(tenantId, userId)` scope.
 */
internal data class ContextSourcesSnapshotDraft(
    val binding: ContextSourcesSnapshotBinding,
    val coverage: ContextSourcesCoverage,
    val issues: List<ContextSourcesIssue>,
    val items: List<AuthorizedContextSourceItem>,
) {
    init {
        require(issues.distinct().size == issues.size) {
            "Context sources draft issues must not contain duplicates."
        }
        when (coverage) {
            ContextSourcesCoverage.Complete -> require(issues.isEmpty()) {
                "Complete coverage must not report issues."
            }
            ContextSourcesCoverage.Partial -> require(issues.isNotEmpty()) {
                "Partial coverage requires at least one issue."
            }
            ContextSourcesCoverage.Unavailable -> {
                require(items.isEmpty()) {
                    "Unavailable coverage must not carry items."
                }
                require(issues.isNotEmpty()) {
                    "Unavailable coverage requires at least one issue."
                }
            }
        }
        val personalOwner = ResourceOwner.User(binding.ownerKey.userId, binding.ownerKey.tenantId)
        val tenantOwner = ResourceOwner.Tenant(binding.ownerKey.tenantId)
        for (item in items) {
            val sourceOwner = item.accessBinding.owner
            require(sourceOwner == personalOwner || sourceOwner == tenantOwner) {
                "Context source item owner is not visible to the snapshot owner."
            }
        }
    }

    override fun toString(): String =
        "ContextSourcesSnapshotDraft(binding=$binding, coverage=$coverage, issues=$issues, itemCount=${items.size})"
}

/** Result of storing a sanitized A73 snapshot into [ContextSourcesSnapshotStore]. */
internal sealed interface ContextSourcesSnapshotPutResult {
    data class Stored(
        val manifest: ContextSourcesResult.Manifest,
        val sanitizedBytes: Long,
        val evictedCount: Int,
    ) : ContextSourcesSnapshotPutResult {
        override fun toString(): String =
            "Stored(snapshotId=${manifest.snapshotId}, itemCount=${manifest.items.size}, " +
                "coverage=${manifest.coverage}, sanitizedBytes=$sanitizedBytes, evictedCount=$evictedCount)"
    }

    /** Store is already closed during backend shutdown/drain; nothing was retained. */
    data object Closed : ContextSourcesSnapshotPutResult
}

/**
 * Live caller and agent state re-verified by Cloud business wiring before reading a snapshot item.
 *
 * The opaque [ContextSourcesSnapshotId] never grants authorization on its own; every read must
 * match the live `(tenant, user, agent)`, revert generation, runner, and `cwd`, and pass per-item
 * live authorization in [ContextSourcesSnapshotStore.read].
 */
internal data class ContextSourcesReadExpectation(
    val ownerKey: ContextSourcesSnapshotOwnerKey,
    val revertClock: RevertClock,
    val runner: ContextRunnerKind,
    val cwd: AgentCwd,
) {
    override fun toString(): String =
        "ContextSourcesReadExpectation(agentId=${ownerKey.agentId}, revertClock=$revertClock, runner=$runner)"
}

/**
 * Per-item binding delivered to the Cloud authorization callback before any text block is sliced
 * or exposed. Contains no text content, filenames, or workspace paths in [toString].
 */
internal data class ContextSourceReadVerification(
    val binding: ContextSourcesSnapshotBinding,
    val itemIndex: Int,
    val kind: ContextSourceKind,
    val sourceBinding: ContextSourceAccessBinding,
)

/** Outcome of Cloud business live per-item authorization re-verification during A73 `read`. */
internal sealed interface ContextSourceAuthorizationResult {
    data object Authorized : ContextSourceAuthorizationResult
    data object Forbidden : ContextSourceAuthorizationResult
    data object SourceUnavailable : ContextSourceAuthorizationResult
    data object SnapshotUnavailable : ContextSourceAuthorizationResult
}

/** Strongly typed outcome of [ContextSourcesSnapshotStore.read]. */
internal sealed interface ContextSourcesReadOutcome {
    data class Found(val result: ContextSourcesResult.Item) : ContextSourcesReadOutcome
    data object SnapshotUnavailable : ContextSourcesReadOutcome
    data class RevertClockMismatch(
        val snapshotRevertClock: RevertClock,
        val liveRevertClock: RevertClock,
    ) : ContextSourcesReadOutcome
    data object WorkspaceBindingMismatch : ContextSourcesReadOutcome
    data class InvalidIndex(val index: Int, val itemCount: Int) : ContextSourcesReadOutcome
    data class InvalidBlock(val index: Int, val block: Int?) : ContextSourcesReadOutcome
    data object Forbidden : ContextSourcesReadOutcome
    data object SourceUnavailable : ContextSourcesReadOutcome
}

/** Aggregate non-sensitive capacity state of [ContextSourcesSnapshotStore]. */
internal data class ContextSourcesSnapshotStats(
    val snapshotCount: Int,
    val totalSanitizedBytes: Long,
    val closed: Boolean,
)

/**
 * Per-API-instance bounded, in-memory-only store for A73 current-workspace context source snapshots.
 *
 * Enforces all approved A73 snapshot bounds:
 * - At most one snapshot per `(tenantId, userId, agentId)`; newer scans replace prior handles.
 * - Opaque 128-bit random handles (`ContextSourcesSnapshotId`) with zero authorization meaning.
 * - Strict non-renewing TTL (at most 5 minutes) checked against both wall clock and monotonic mark.
 * - Per-snapshot limits: at most 256 items and 2 MiB sanitized UTF-8 text (tail-truncated in order
 *   with [ContextSourcesIssue.SnapshotLimitReached] and [ContextSourcesCoverage.Partial]).
 * - Per-instance limits: at most 256 snapshots and 32 MiB total sanitized UTF-8 text (expired
 *   entries purged first, then oldest-created snapshots evicted in FIFO order).
 * - Sanitizes allowlisted text via [sanitizeContextInspectionText], measures via `utf8ByteLength` +
 *   `estimateUtf8BytesTokens`, and slices progressive UTF-16 blocks via
 *   [resolveContextTextBlockOrNull] into [ContextTextBody].
 * - Requires mandatory per-item live authorization outside the store lock before any block bounds
 *   check or text release; re-verifies snapshot liveness after authorization returns.
 * - Periodic expiry cleanup on a child coroutine scope and immediate memory release on [close] or
 *   parent scope cancellation. Never writes to PG, Redis, SQLite, disk, or logs.
 */
internal class ContextSourcesSnapshotStore(
    parentScope: CoroutineScope,
    private val clock: Clock = Clock.System,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val snapshotTtl: Duration = ContextSourcesLimits.SnapshotTtl,
    private val maxItemsPerSnapshot: Int = ContextSourcesLimits.MaxItemsPerSnapshot,
    private val maxSnapshotSanitizedBytes: Long = ContextSourcesLimits.MaxSnapshotSanitizedBytes,
    private val maxSnapshotsPerInstance: Int = ContextSourcesLimits.MaxSnapshotsPerInstance,
    private val maxInstanceTotalBytes: Long = ContextSourcesLimits.MaxInstanceTotalBytes,
    private val cleanupInterval: Duration = DefaultSnapshotCleanupInterval,
    private val snapshotIdGenerator: () -> ContextSourcesSnapshotId = ::generateContextSourcesSnapshotId,
) : CoroutineCloseable {
    init {
        require(snapshotTtl.isPositive() && snapshotTtl <= ContextSourcesLimits.SnapshotTtl) {
            "Snapshot TTL ($snapshotTtl) must be in (0, ${ContextSourcesLimits.SnapshotTtl}]."
        }
        require(maxItemsPerSnapshot in 1..ContextSourcesLimits.MaxItemsPerSnapshot) {
            "maxItemsPerSnapshot ($maxItemsPerSnapshot) must be in 1..${ContextSourcesLimits.MaxItemsPerSnapshot}."
        }
        require(maxSnapshotSanitizedBytes in 0L..ContextSourcesLimits.MaxSnapshotSanitizedBytes) {
            "maxSnapshotSanitizedBytes ($maxSnapshotSanitizedBytes) must be in 0..${ContextSourcesLimits.MaxSnapshotSanitizedBytes}."
        }
        require(maxSnapshotsPerInstance in 1..ContextSourcesLimits.MaxSnapshotsPerInstance) {
            "maxSnapshotsPerInstance ($maxSnapshotsPerInstance) must be in 1..${ContextSourcesLimits.MaxSnapshotsPerInstance}."
        }
        require(maxInstanceTotalBytes in maxSnapshotSanitizedBytes..ContextSourcesLimits.MaxInstanceTotalBytes) {
            "maxInstanceTotalBytes ($maxInstanceTotalBytes) must be in $maxSnapshotSanitizedBytes..${ContextSourcesLimits.MaxInstanceTotalBytes}."
        }
        require(cleanupInterval.isPositive() && cleanupInterval.isFinite()) {
            "cleanupInterval ($cleanupInterval) must be positive and finite."
        }
    }

    private val lock = Any()
    private val snapshotsByOwner = LinkedHashMap<ContextSourcesSnapshotOwnerKey, StoredSnapshot>()
    private val activeSnapshotIds = HashSet<ContextSourcesSnapshotId>()
    private var totalSanitizedBytes: Long = 0L
    private var presealed: Boolean = false
    private var closed: Boolean = false
    private var cleanupStarted: Boolean = false
    private val cleanupScope: CoroutineScope = parentScope.supervisorChildScope(
        CoroutineName("cloud-context-sources-snapshot-store"),
    )

    init {
        cleanupScope.coroutineContext.job.invokeOnCompletion {
            clearAndMarkClosed()
        }
    }

    /** Idempotently starts the periodic background cleanup loop for expired snapshots. */
    fun start() {
        val shouldLaunch = synchronized(lock) {
            if (closed || cleanupStarted) {
                false
            } else {
                cleanupStarted = true
                true
            }
        }
        if (!shouldLaunch) return
        cleanupScope.launch(CoroutineName("cloud-context-sources-snapshot-cleanup")) {
            while (true) {
                delay(cleanupInterval)
                if (isClosed()) break
                purgeExpired()
            }
        }
    }

    /**
     * Sanitizes, measures, budgets, and stores one A73 snapshot, replacing any existing snapshot
     * for [ContextSourcesSnapshotBinding.ownerKey].
     *
     * Sanitization and UTF-8 measurement run outside the store lock so concurrent callers do not
     * contend on CPU work.
     */
    fun put(draft: ContextSourcesSnapshotDraft): ContextSourcesSnapshotPutResult {
        if (isClosedOrPresealed()) return ContextSourcesSnapshotPutResult.Closed

        val prepared = prepareSnapshot(draft)
        val ownerKey = draft.binding.ownerKey

        return synchronized(lock) {
            if (closed || presealed) return@synchronized ContextSourcesSnapshotPutResult.Closed

            val now = clock.now()
            val createdMark = timeSource.markNow()
            purgeExpiredLocked(now)

            val previous = snapshotsByOwner[ownerKey]
            val previousId = previous?.snapshotId
            if (previous != null) {
                removeEntryLocked(previous)
            }

            var evictedCount = 0
            while (
                snapshotsByOwner.size >= maxSnapshotsPerInstance ||
                totalSanitizedBytes > maxInstanceTotalBytes - prepared.sanitizedBytes
            ) {
                val oldestIterator = snapshotsByOwner.entries.iterator()
                if (!oldestIterator.hasNext()) break
                val oldest = oldestIterator.next().value
                oldestIterator.remove()
                activeSnapshotIds.remove(oldest.snapshotId)
                totalSanitizedBytes = (totalSanitizedBytes - oldest.sanitizedBytes).coerceAtLeast(0L)
                evictedCount += 1
            }

            val snapshotId = generateUniqueSnapshotIdLocked(previousId)
            val expiresAt = now + snapshotTtl
            val stored = StoredSnapshot(
                snapshotId = snapshotId,
                binding = draft.binding,
                expiresAt = expiresAt,
                createdMark = createdMark,
                ttl = snapshotTtl,
                sanitizedBytes = prepared.sanitizedBytes,
                items = prepared.storedItems,
            )
            snapshotsByOwner[ownerKey] = stored
            activeSnapshotIds.add(snapshotId)
            totalSanitizedBytes += stored.sanitizedBytes

            val manifest = ContextSourcesResult.Manifest(
                snapshotId = snapshotId,
                observedHead = draft.binding.observedHead,
                settingsPosition = draft.binding.settingsPosition,
                runner = draft.binding.runner,
                readAt = now,
                expiresAt = expiresAt,
                coverage = prepared.coverage,
                issues = prepared.issues,
                meterId = ContextSourcesLimits.MeterId,
                items = prepared.manifestItems,
            )
            ContextSourcesSnapshotPutResult.Stored(
                manifest = manifest,
                sanitizedBytes = stored.sanitizedBytes,
                evictedCount = evictedCount,
            )
        }
    }

    /**
     * Reads one progressive UTF-16 block (or restricted explanation) from a live snapshot after:
     * 1. Verifying owner slot, non-expiry (non-renewing), handle match, `revertClock`, `runner`,
     *    and `cwd` under the store lock.
     * 2. Executing [authorizeItem] outside the store lock with the exact per-item
     *    [ContextSourceAccessBinding] so the handle never substitutes for live authorization.
     * 3. Re-verifying the snapshot was not expired, replaced, evicted, or closed during
     *    authorization.
     * 4. Resolving [ContextSourcesQuery.Read.block] via [resolveContextTextBlockOrNull] (or
     *    accepting only `0` / `null` for restricted items).
     */
    suspend fun read(
        expectation: ContextSourcesReadExpectation,
        query: ContextSourcesQuery.Read,
        authorizeItem: suspend (ContextSourceReadVerification) -> ContextSourceAuthorizationResult,
    ): ContextSourcesReadOutcome {
        val candidate = synchronized(lock) {
            if (closed) return@synchronized CandidateLookup.Outcome(ContextSourcesReadOutcome.SnapshotUnavailable)

            val entry = snapshotsByOwner[expectation.ownerKey]
                ?: return@synchronized CandidateLookup.Outcome(ContextSourcesReadOutcome.SnapshotUnavailable)

            val now = clock.now()
            if (entry.isExpired(now)) {
                removeEntryLocked(entry)
                return@synchronized CandidateLookup.Outcome(ContextSourcesReadOutcome.SnapshotUnavailable)
            }

            if (entry.snapshotId != query.snapshotId) {
                return@synchronized CandidateLookup.Outcome(ContextSourcesReadOutcome.SnapshotUnavailable)
            }

            val snapshotClock = entry.binding.revertClock
            if (snapshotClock != expectation.revertClock) {
                if (expectation.revertClock.value > snapshotClock.value) {
                    removeEntryLocked(entry)
                }
                return@synchronized CandidateLookup.Outcome(
                    ContextSourcesReadOutcome.RevertClockMismatch(
                        snapshotRevertClock = snapshotClock,
                        liveRevertClock = expectation.revertClock,
                    ),
                )
            }

            if (entry.binding.runner != expectation.runner || entry.binding.cwd != expectation.cwd) {
                return@synchronized CandidateLookup.Outcome(ContextSourcesReadOutcome.WorkspaceBindingMismatch)
            }

            if (query.index !in entry.items.indices) {
                return@synchronized CandidateLookup.Outcome(
                    ContextSourcesReadOutcome.InvalidIndex(
                        index = query.index,
                        itemCount = entry.items.size,
                    ),
                )
            }

            val item = entry.items[query.index]
            CandidateLookup.Ready(
                entry = entry,
                item = item,
                verification = ContextSourceReadVerification(
                    binding = entry.binding,
                    itemIndex = query.index,
                    kind = item.kind,
                    sourceBinding = item.accessBinding,
                ),
            )
        }

        val ready = when (candidate) {
            is CandidateLookup.Outcome -> return candidate.outcome
            is CandidateLookup.Ready -> candidate
        }

        when (authorizeItem(ready.verification)) {
            ContextSourceAuthorizationResult.Authorized -> Unit
            ContextSourceAuthorizationResult.Forbidden -> return ContextSourcesReadOutcome.Forbidden
            ContextSourceAuthorizationResult.SourceUnavailable -> return ContextSourcesReadOutcome.SourceUnavailable
            ContextSourceAuthorizationResult.SnapshotUnavailable -> return ContextSourcesReadOutcome.SnapshotUnavailable
        }

        val stillValid = synchronized(lock) {
            if (closed) return@synchronized false
            val current = snapshotsByOwner[expectation.ownerKey] ?: return@synchronized false
            if (current !== ready.entry) return@synchronized false
            if (current.isExpired(clock.now())) {
                removeEntryLocked(current)
                return@synchronized false
            }
            true
        }
        if (!stillValid) return ContextSourcesReadOutcome.SnapshotUnavailable

        val body = when (val payload = ready.item.payload) {
            is StoredSourcePayload.Restricted -> {
                if (query.block != null && query.block != 0) {
                    return ContextSourcesReadOutcome.InvalidBlock(index = query.index, block = query.block)
                }
                ContextTextBody.Restricted(payload.reason)
            }
            is StoredSourcePayload.SanitizedText -> {
                val range = resolveContextTextBlockOrNull(payload.text, query.block)
                    ?: return ContextSourcesReadOutcome.InvalidBlock(index = query.index, block = query.block)
                ContextTextBody.Content(
                    block = range.block,
                    start = range.start,
                    total = range.total,
                    text = payload.text.substring(range.start, range.endExclusive),
                )
            }
        }

        return ContextSourcesReadOutcome.Found(
            ContextSourcesResult.Item(
                snapshotId = ready.entry.snapshotId,
                index = query.index,
                body = body,
            ),
        )
    }

    /** Removes the snapshot held for [ownerKey], if any. */
    fun invalidate(ownerKey: ContextSourcesSnapshotOwnerKey): Boolean = synchronized(lock) {
        val existing = snapshotsByOwner[ownerKey] ?: return@synchronized false
        removeEntryLocked(existing)
        true
    }

    /** Removes all snapshots bound to [agentId] across callers on this instance. */
    fun invalidateAgent(agentId: AgentId): Int = invalidateMatching { it.agentId == agentId }

    /** Removes all snapshots bound to `(tenantId, userId)` on this instance. */
    fun invalidateUser(tenantId: TenantId, userId: UserId): Int =
        invalidateMatching { it.tenantId == tenantId && it.userId == userId }

    /** Removes all snapshots bound to [tenantId] on this instance. */
    fun invalidateTenant(tenantId: TenantId): Int = invalidateMatching { it.tenantId == tenantId }

    /** Removes all expired snapshots immediately and returns the number reclaimed. */
    fun purgeExpired(): Int = synchronized(lock) {
        if (closed) 0 else purgeExpiredLocked(clock.now())
    }

    /** Returns non-sensitive aggregate store metrics after reclaiming any expired snapshots. */
    fun stats(): ContextSourcesSnapshotStats = synchronized(lock) {
        if (!closed) {
            purgeExpiredLocked(clock.now())
        }
        ContextSourcesSnapshotStats(
            snapshotCount = snapshotsByOwner.size,
            totalSanitizedBytes = totalSanitizedBytes,
            closed = closed,
        )
    }

    /**
     * Pre-seals the context-sources cache by evicting all cached snapshots and rejecting further puts
     * without permanently closing the store so an authorized reversible revoke can reopen it.
     */
    fun preseal() {
        synchronized(lock) {
            presealed = true
            snapshotsByOwner.clear()
            activeSnapshotIds.clear()
            totalSanitizedBytes = 0L
        }
    }

    /** Re-opens the context-sources cache after an authorized reversible pre-seal revoke. */
    fun reopenPreseal() {
        synchronized(lock) {
            if (!closed) presealed = false
        }
    }

    /** Immediately releases all retained snapshots and cancels/joins the periodic cleanup loop. */
    override suspend fun close() {
        clearAndMarkClosed()
        cleanupScope.cancelAndJoin()
    }

    private fun isClosed(): Boolean = synchronized(lock) { closed }
    private fun isClosedOrPresealed(): Boolean = synchronized(lock) { closed || presealed }

    private fun clearAndMarkClosed() {
        synchronized(lock) {
            closed = true
            snapshotsByOwner.clear()
            activeSnapshotIds.clear()
            totalSanitizedBytes = 0L
        }
    }

    private fun prepareSnapshot(draft: ContextSourcesSnapshotDraft): PreparedSnapshot {
        val capacity = minOf(draft.items.size, maxItemsPerSnapshot)
        val storedItems = ArrayList<StoredSourceItem>(capacity)
        val manifestItems = ArrayList<ContextSourceItem>(capacity)
        var sanitizedBytes = 0L
        var snapshotLimitReached = false

        for (source in draft.items) {
            if (storedItems.size >= maxItemsPerSnapshot) {
                snapshotLimitReached = true
                break
            }
            when (val payload = source.payload) {
                is AuthorizedContextSourcePayload.Restricted -> {
                    val index = storedItems.size
                    storedItems += StoredSourceItem(
                        kind = source.kind,
                        accessBinding = source.accessBinding,
                        payload = StoredSourcePayload.Restricted(payload.reason),
                    )
                    manifestItems += ContextSourceItem(
                        index = index,
                        kind = source.kind,
                        metric = ContextSourceMetric.Restricted(payload.reason),
                    )
                }
                is AuthorizedContextSourcePayload.AllowlistedText -> {
                    val sanitized = sanitizeContextInspectionText(payload.text)
                    val itemBytes = utf8ByteLength(sanitized)
                    if (itemBytes > maxSnapshotSanitizedBytes - sanitizedBytes) {
                        snapshotLimitReached = true
                        break
                    }
                    val estimatedTokens = estimateUtf8BytesTokens(itemBytes)
                    val index = storedItems.size
                    sanitizedBytes += itemBytes
                    storedItems += StoredSourceItem(
                        kind = source.kind,
                        accessBinding = source.accessBinding,
                        payload = StoredSourcePayload.SanitizedText(sanitized),
                    )
                    manifestItems += ContextSourceItem(
                        index = index,
                        kind = source.kind,
                        metric = ContextSourceMetric.Measured(estimatedTokens),
                    )
                }
            }
        }

        val finalIssues = buildList(draft.issues.size + if (snapshotLimitReached) 1 else 0) {
            addAll(draft.issues)
            if (snapshotLimitReached && ContextSourcesIssue.SnapshotLimitReached !in draft.issues) {
                add(ContextSourcesIssue.SnapshotLimitReached)
            }
        }
        val finalCoverage = when {
            draft.coverage == ContextSourcesCoverage.Unavailable -> ContextSourcesCoverage.Unavailable
            snapshotLimitReached -> ContextSourcesCoverage.Partial
            else -> draft.coverage
        }

        return PreparedSnapshot(
            coverage = finalCoverage,
            issues = finalIssues,
            sanitizedBytes = sanitizedBytes,
            storedItems = storedItems,
            manifestItems = manifestItems,
        )
    }

    private fun purgeExpiredLocked(now: Instant): Int {
        var removed = 0
        val iterator = snapshotsByOwner.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (entry.isExpired(now)) {
                iterator.remove()
                activeSnapshotIds.remove(entry.snapshotId)
                totalSanitizedBytes = (totalSanitizedBytes - entry.sanitizedBytes).coerceAtLeast(0L)
                removed += 1
            }
        }
        return removed
    }

    private fun removeEntryLocked(entry: StoredSnapshot) {
        snapshotsByOwner.remove(entry.binding.ownerKey)
        activeSnapshotIds.remove(entry.snapshotId)
        totalSanitizedBytes = (totalSanitizedBytes - entry.sanitizedBytes).coerceAtLeast(0L)
    }

    private fun invalidateMatching(predicate: (ContextSourcesSnapshotOwnerKey) -> Boolean): Int =
        synchronized(lock) {
            var removed = 0
            val iterator = snapshotsByOwner.entries.iterator()
            while (iterator.hasNext()) {
                val (ownerKey, entry) = iterator.next()
                if (predicate(ownerKey)) {
                    iterator.remove()
                    activeSnapshotIds.remove(entry.snapshotId)
                    totalSanitizedBytes = (totalSanitizedBytes - entry.sanitizedBytes).coerceAtLeast(0L)
                    removed += 1
                }
            }
            removed
        }

    private fun generateUniqueSnapshotIdLocked(previousId: ContextSourcesSnapshotId?): ContextSourcesSnapshotId {
        repeat(MaxSnapshotIdAttempts) {
            val candidate = snapshotIdGenerator()
            if (candidate != previousId && candidate !in activeSnapshotIds) {
                return candidate
            }
        }
        error("Failed to generate a unique context sources snapshot handle.")
    }

    private sealed interface StoredSourcePayload {
        data class SanitizedText(val text: String) : StoredSourcePayload {
            override fun toString(): String = "SanitizedText(length=${text.length})"
        }

        data class Restricted(val reason: ContextRestrictedReason) : StoredSourcePayload
    }

    private data class StoredSourceItem(
        val kind: ContextSourceKind,
        val accessBinding: ContextSourceAccessBinding,
        val payload: StoredSourcePayload,
    )

    private class StoredSnapshot(
        val snapshotId: ContextSourcesSnapshotId,
        val binding: ContextSourcesSnapshotBinding,
        val expiresAt: Instant,
        val createdMark: TimeMark,
        val ttl: Duration,
        val sanitizedBytes: Long,
        val items: List<StoredSourceItem>,
    ) {
        fun isExpired(now: Instant): Boolean = now >= expiresAt || createdMark.elapsedNow() >= ttl
    }

    private class PreparedSnapshot(
        val coverage: ContextSourcesCoverage,
        val issues: List<ContextSourcesIssue>,
        val sanitizedBytes: Long,
        val storedItems: List<StoredSourceItem>,
        val manifestItems: List<ContextSourceItem>,
    )

    private sealed interface CandidateLookup {
        data class Outcome(val outcome: ContextSourcesReadOutcome) : CandidateLookup
        data class Ready(
            val entry: StoredSnapshot,
            val item: StoredSourceItem,
            val verification: ContextSourceReadVerification,
        ) : CandidateLookup
    }
}

private fun generateContextSourcesSnapshotId(): ContextSourcesSnapshotId {
    val bytes = ByteArray(SnapshotIdByteLength)
    SnapshotIdRandom.nextBytes(bytes)
    return ContextSourcesSnapshotId(SnapshotIdEncoder.encodeToString(bytes))
}

private fun ResourceOwner.safeKindLabel(): String = when (this) {
    is ResourceOwner.User -> "user"
    is ResourceOwner.Tenant -> "tenant"
    ResourceOwner.Platform -> "platform"
}
