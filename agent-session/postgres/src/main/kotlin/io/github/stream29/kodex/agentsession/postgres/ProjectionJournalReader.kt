package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.app.sessioncatalog.contract.AgentLanePosition
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjectionLane
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermarkBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermarkContinuityResult
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermarkRange
import io.github.stream29.kodex.app.sessioncatalog.contract.CommittedPersonalChangeEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.CommittedResourceChangeEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedAffectedScopes
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedPersonalChangeBatch
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedResourceChangeBatch
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalBatchFoldResult
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionJournalLimits
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionLaneBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceBatchFoldResult
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceContinuityFailure
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceContinuityResult
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceLaneBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.foldPersonalChangeEntries
import io.github.stream29.kodex.app.sessioncatalog.contract.foldResourceChangeEntries
import io.github.stream29.kodex.app.sessioncatalog.contract.verifyAgentWatermarkContinuity
import io.github.stream29.kodex.app.sessioncatalog.contract.verifyResourceWatermarkContinuity
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import kotlinx.coroutines.CancellationException
import java.sql.Connection
import java.time.OffsetDateTime
import kotlin.time.Instant

private const val PersonalScopeKind: String = "personal"
private const val TenantResourceScopeKind: String = "tenant_resource"
private const val ResourceLaneIndex: Int = 0

/** Result of reading an authorized owner's 8-lane personal watermark inside a single RR RO transaction (§2.6, §5.3). */
public sealed interface PersonalWatermarkReadResult {
    public data class Ready(
        public val owner: ProjectionOwner,
        public val bounds: AgentWatermarkBounds,
    ) : PersonalWatermarkReadResult {
        public val watermark: AgentWatermark
            get() = bounds.tailWatermark
    }

    /** Owner or tenant is missing, deleting (`deleting_at IS NOT NULL`), or caller role drifted. */
    public data class PrincipalUnavailable(
        public val owner: ProjectionOwner,
    ) : PersonalWatermarkReadResult

    /** Active principal's `projection_lane` rows are missing, duplicated, or structurally corrupted. */
    public data class ResyncRequired(
        public val scope: ProjectionScope.Personal,
        public val reason: ProjectionResyncReason,
    ) : PersonalWatermarkReadResult
}

/**
 * Result of consuming a personal owner's complete `(H_old, H_new]` durable changes within one
 * caller-owned `REPEATABLE READ READ ONLY` transaction (§2.6).
 *
 * [ProjectionJournalReader] never mutates or advances any stored consumer position; the caller
 * advances its stored watermark to [Consumed.newWatermark] only after confirming incorporation
 * into canonical broadcast or completing an explicit resync.
 */
public sealed interface PersonalJournalConsumeResult {
    public data class Consumed(
        public val owner: ProjectionOwner,
        public val range: AgentWatermarkRange,
        public val bounds: AgentWatermarkBounds,
        public val entries: List<CommittedPersonalChangeEntry>,
        public val folded: FoldedPersonalChangeBatch,
    ) : PersonalJournalConsumeResult {
        public val previousWatermark: AgentWatermark
            get() = range.oldWatermark

        public val newWatermark: AgentWatermark
            get() = range.newWatermark

        public val hasChanges: Boolean
            get() = range.hasDurableChanges
    }

    /** Owner or tenant is missing, deleting (`deleting_at IS NOT NULL`), or caller role drifted. */
    public data class PrincipalUnavailable(
        public val owner: ProjectionOwner,
    ) : PersonalJournalConsumeResult

    /**
     * Explicit resync signal for discontinuity (`H_old < retained_from` or `H_old > tail`),
     * missing/out-of-order rows, decode/invariant corruption, oversized payload, explicit
     * `ScopeResyncRequired` marker, or bounded delta budget overflow without truncation.
     */
    public data class ResyncRequired(
        public val scope: ProjectionScope.Personal,
        public val reason: ProjectionResyncReason,
        public val currentBounds: AgentWatermarkBounds? = null,
        public val trimmedGapLanes: Set<AgentProjectionLane> = emptySet(),
        public val aheadOfTailLanes: Set<AgentProjectionLane> = emptySet(),
    ) : PersonalJournalConsumeResult
}

/** Result of reading a tenant's independent single resource lane watermark in one RR RO transaction (§2.6). */
public sealed interface ResourceWatermarkReadResult {
    public data class Ready(
        public val tenantId: TenantId,
        public val bounds: ResourceLaneBounds,
    ) : ResourceWatermarkReadResult {
        public val watermark: ResourceWatermark
            get() = bounds.tail
    }

    /** Tenant is missing/deleting, or an authorized caller is missing/deleting/role-mismatched. */
    public data class TenantUnavailable(
        public val tenantId: TenantId,
    ) : ResourceWatermarkReadResult

    /** Active tenant's resource lane row is missing, duplicated, or structurally corrupted. */
    public data class RebuildResourceCoverageRequired(
        public val scope: ProjectionScope.TenantResource,
        public val reason: ProjectionResyncReason,
    ) : ResourceWatermarkReadResult
}

/**
 * Result of consuming one tenant's independent single resource lane `(h_old, h_new]` within one
 * caller-owned `REPEATABLE READ READ ONLY` transaction (§2.6).
 *
 * Strictly orthogonal to personal [AgentWatermark]: resource discontinuities or corruption only
 * rebuild resource coverage and never block or resync personal Agent queries. Never mutates or
 * advances the caller's stored resource position before caller confirmation.
 */
public sealed interface ResourceJournalConsumeResult {
    public data class Consumed(
        public val tenantId: TenantId,
        public val previous: ResourceWatermark,
        public val current: ResourceWatermark,
        public val bounds: ResourceLaneBounds,
        public val entries: List<CommittedResourceChangeEntry>,
        public val folded: FoldedResourceChangeBatch,
    ) : ResourceJournalConsumeResult {
        public val hasChanges: Boolean
            get() = previous != current
    }

    /** Tenant is missing/deleting, or an authorized caller is missing/deleting/role-mismatched. */
    public data class TenantUnavailable(
        public val tenantId: TenantId,
    ) : ResourceJournalConsumeResult

    /** Explicit resource-coverage rebuild signal without affecting personal Agent lanes. */
    public data class RebuildResourceCoverageRequired(
        public val scope: ProjectionScope.TenantResource,
        public val reason: ProjectionResyncReason,
        public val currentBounds: ResourceLaneBounds? = null,
        public val continuityFailure: ResourceContinuityFailure? = null,
    ) : ResourceJournalConsumeResult
}

/**
 * Read-only bounded projection journal consumer operating strictly on the caller's active
 * primary `REPEATABLE READ READ ONLY` JDBC [Connection] (R5 §2.1–§2.3, §2.6).
 *
 * Invariants:
 * - Never creates, alters, commits, or rolls back transactions; never acquires row/table locks.
 * - Never performs cross-transaction supplementary reads; all principal checks, lane bounds,
 *   and `(H_old, H_new]` rows execute under the caller's single RR snapshot.
 * - Never advances caller watermarks before caller confirmation.
 * - Never wraps `Long.MAX_VALUE` positions or truncates oversized/corrupted batches.
 * - Personal 8-lane consumption (`H_agent`) and tenant single-lane resource consumption
 *   (`h_resource`) are strictly independent.
 */
public object ProjectionJournalReader {
    /**
     * Verifies the authenticated [caller] (active user + active tenant + matching role) and reads
     * their 8 personal lane bounds (`retained_from`, `tail`) inside the caller's RR RO transaction.
     */
    public fun readPersonalWatermark(
        connection: Connection,
        caller: UserContext,
    ): PersonalWatermarkReadResult {
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        return readPersonalWatermarkInternal(
            connection = connection,
            owner = owner,
            expectedRole = caller.role,
        )
    }

    /**
     * Verifies that [owner] and its tenant are active (`deleting_at IS NULL`) and reads all 8
     * personal lane bounds (`retained_from`, `tail`) inside the caller's RR RO transaction.
     */
    public fun readPersonalWatermarkForOwner(
        connection: Connection,
        owner: ProjectionOwner,
    ): PersonalWatermarkReadResult = readPersonalWatermarkInternal(
        connection = connection,
        owner = owner,
        expectedRole = null,
    )

    /**
     * Verifies [caller] authorization, checks 8-lane continuity from [fromWatermark], reads the
     * complete contiguous `(fromWatermark, H_new]` change rows, decodes via [JournalCodec], and
     * folds via [foldPersonalChangeEntries] inside the caller's single RR RO transaction.
     */
    public fun consumePersonalChanges(
        connection: Connection,
        caller: UserContext,
        fromWatermark: AgentWatermark,
        maxEntriesPerLane: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
        maxTotalEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_OWNER,
    ): PersonalJournalConsumeResult {
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        return consumePersonalChangesInternal(
            connection = connection,
            owner = owner,
            expectedRole = caller.role,
            fromWatermark = fromWatermark,
            maxEntriesPerLane = maxEntriesPerLane,
            maxTotalEntries = maxTotalEntries,
        )
    }

    /**
     * Verifies active [owner] liveness, checks 8-lane continuity from [fromWatermark], reads the
     * complete contiguous `(fromWatermark, H_new]` change rows, decodes via [JournalCodec], and
     * folds via [foldPersonalChangeEntries] inside the caller's single RR RO transaction.
     */
    public fun consumePersonalChangesForOwner(
        connection: Connection,
        owner: ProjectionOwner,
        fromWatermark: AgentWatermark,
        maxEntriesPerLane: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
        maxTotalEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_OWNER,
    ): PersonalJournalConsumeResult = consumePersonalChangesInternal(
        connection = connection,
        owner = owner,
        expectedRole = null,
        fromWatermark = fromWatermark,
        maxEntriesPerLane = maxEntriesPerLane,
        maxTotalEntries = maxTotalEntries,
    )

    /**
     * Verifies active non-deleting [tenantId] and reads its independent single resource lane
     * bounds (`retained_from`, `tail`) inside the caller's RR RO transaction.
     */
    public fun readResourceWatermark(
        connection: Connection,
        tenantId: TenantId,
    ): ResourceWatermarkReadResult = readResourceWatermarkInternal(
        connection = connection,
        tenantId = tenantId,
        caller = null,
    )

    /**
     * Verifies authenticated [caller] (active user + active tenant + matching role) and reads
     * `caller.tenantId`'s independent single resource lane bounds inside the caller's RR RO transaction.
     */
    public fun readResourceWatermark(
        connection: Connection,
        caller: UserContext,
    ): ResourceWatermarkReadResult = readResourceWatermarkInternal(
        connection = connection,
        tenantId = caller.tenantId,
        caller = caller,
    )

    /**
     * Consumes the independent single resource lane `(fromWatermark, h_new]` for active [tenantId]
     * within the caller's single RR RO transaction, enforcing the same per-lane bounded retention
     * limit without touching or blocking personal Agent queries.
     */
    public fun consumeResourceChanges(
        connection: Connection,
        tenantId: TenantId,
        fromWatermark: ResourceWatermark,
        maxEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
    ): ResourceJournalConsumeResult = consumeResourceChangesInternal(
        connection = connection,
        tenantId = tenantId,
        caller = null,
        fromWatermark = fromWatermark,
        maxEntries = maxEntries,
    )

    /**
     * Verifies authenticated [caller] and consumes `caller.tenantId`'s independent single resource
     * lane `(fromWatermark, h_new]` within the caller's single RR RO transaction. Callers filter
     * visibility using [FoldedResourceChangeBatch.visibleResourceKindsFor].
     */
    public fun consumeResourceChanges(
        connection: Connection,
        caller: UserContext,
        fromWatermark: ResourceWatermark,
        maxEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
    ): ResourceJournalConsumeResult = consumeResourceChangesInternal(
        connection = connection,
        tenantId = caller.tenantId,
        caller = caller,
        fromWatermark = fromWatermark,
        maxEntries = maxEntries,
    )
}

private fun readPersonalWatermarkInternal(
    connection: Connection,
    owner: ProjectionOwner,
    expectedRole: TenantRole?,
): PersonalWatermarkReadResult {
    if (!verifyRepeatableReadOnlyPersonalPrincipal(connection, owner, expectedRole)) {
        return PersonalWatermarkReadResult.PrincipalUnavailable(owner)
    }
    val personalScope = ProjectionScope.Personal(owner)
    val bounds = readPersonalLaneBoundsOrNull(connection, owner, personalScope)
        ?: return PersonalWatermarkReadResult.ResyncRequired(
            scope = personalScope,
            reason = ProjectionResyncReason.JournalCorruption,
        )
    return PersonalWatermarkReadResult.Ready(owner = owner, bounds = bounds)
}

private fun consumePersonalChangesInternal(
    connection: Connection,
    owner: ProjectionOwner,
    expectedRole: TenantRole?,
    fromWatermark: AgentWatermark,
    maxEntriesPerLane: Int,
    maxTotalEntries: Int,
): PersonalJournalConsumeResult {
    require(maxEntriesPerLane in 1..ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE) {
        "maxEntriesPerLane must be in 1..${ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE} (got $maxEntriesPerLane)."
    }
    require(maxTotalEntries in 1..ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_OWNER) {
        "maxTotalEntries must be in 1..${ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_OWNER} (got $maxTotalEntries)."
    }

    if (!verifyRepeatableReadOnlyPersonalPrincipal(connection, owner, expectedRole)) {
        return PersonalJournalConsumeResult.PrincipalUnavailable(owner)
    }

    val personalScope = ProjectionScope.Personal(owner)
    val bounds = readPersonalLaneBoundsOrNull(connection, owner, personalScope)
        ?: return PersonalJournalConsumeResult.ResyncRequired(
            scope = personalScope,
            reason = ProjectionResyncReason.JournalCorruption,
        )

    val continuity = when (val check = verifyAgentWatermarkContinuity(previous = fromWatermark, bounds = bounds)) {
        is AgentWatermarkContinuityResult.Continuous -> check
        is AgentWatermarkContinuityResult.ResyncRequired -> return PersonalJournalConsumeResult.ResyncRequired(
            scope = personalScope,
            reason = ProjectionResyncReason.LaneDiscontinuity,
            currentBounds = bounds,
            trimmedGapLanes = check.trimmedGapLanes,
            aheadOfTailLanes = check.aheadOfTailLanes,
        )
    }

    val newWatermark = continuity.current
    if (!continuity.hasChanges) {
        return PersonalJournalConsumeResult.Consumed(
            owner = owner,
            range = continuity.range,
            bounds = bounds,
            entries = emptyList(),
            folded = FoldedPersonalChangeBatch(
                owner = owner,
                agentChanges = emptyMap(),
                treeRemovals = emptyMap(),
                scheduleChanges = emptyMap(),
                affectedScopes = FoldedAffectedScopes.Empty,
            ),
        )
    }

    // Check bounded per-lane and per-owner budgets before issuing the change query (no truncation, no overflow).
    var totalExpected = 0L
    val expectedByLane = LongArray(AgentProjectionLane.COUNT)
    for (lane in AgentProjectionLane.All) {
        val fromPos = fromWatermark[lane]
        val toPos = newWatermark[lane]
        val delta = toPos - fromPos
        if (delta > maxEntriesPerLane.toLong()) {
            return PersonalJournalConsumeResult.ResyncRequired(
                scope = personalScope,
                reason = ProjectionResyncReason.DeltaBudgetExceeded,
                currentBounds = bounds,
            )
        }
        expectedByLane[lane.index] = delta
        totalExpected += delta
        if (totalExpected > maxTotalEntries.toLong()) {
            return PersonalJournalConsumeResult.ResyncRequired(
                scope = personalScope,
                reason = ProjectionResyncReason.DeltaBudgetExceeded,
                currentBounds = bounds,
            )
        }
    }

    val sqlScope = personalSqlScopeOrNull(personalScope)
        ?: return PersonalJournalConsumeResult.ResyncRequired(
            scope = personalScope,
            reason = ProjectionResyncReason.JournalCorruption,
            currentBounds = bounds,
        )

    val entries = ArrayList<CommittedPersonalChangeEntry>(totalExpected.toInt())
    val lastSeenByLane = LongArray(AgentProjectionLane.COUNT) { idx -> fromWatermark[AgentProjectionLane(idx)] }
    val readCountByLane = LongArray(AgentProjectionLane.COUNT)
    var lastLaneSeen = -1
    var totalRead = 0L

    connection.prepareStatement(SelectPersonalChangesSql).use { stmt ->
        for (laneIdx in 0 until AgentProjectionLane.COUNT) {
            val lane = AgentProjectionLane(laneIdx)
            stmt.setLong(laneIdx * 2 + 1, fromWatermark[lane])
            stmt.setLong(laneIdx * 2 + 2, newWatermark[lane])
        }
        stmt.setString(17, sqlScope)

        stmt.executeQuery().use { rows ->
            while (rows.next()) {
                val laneInt = rows.getInt(1)
                if (rows.wasNull() || laneInt !in 0 until AgentProjectionLane.COUNT || laneInt < lastLaneSeen) {
                    return PersonalJournalConsumeResult.ResyncRequired(
                        scope = personalScope,
                        reason = ProjectionResyncReason.JournalCorruption,
                        currentBounds = bounds,
                    )
                }
                lastLaneSeen = laneInt

                val position = rows.getLong(2)
                if (rows.wasNull() || position < 1L) {
                    return PersonalJournalConsumeResult.ResyncRequired(
                        scope = personalScope,
                        reason = ProjectionResyncReason.JournalCorruption,
                        currentBounds = bounds,
                    )
                }

                val lane = AgentProjectionLane(laneInt)
                val previousPos = lastSeenByLane[laneInt]
                val targetPos = newWatermark[lane]
                if (position <= previousPos || position > targetPos || (position - previousPos) != 1L) {
                    return PersonalJournalConsumeResult.ResyncRequired(
                        scope = personalScope,
                        reason = ProjectionResyncReason.JournalCorruption,
                        currentBounds = bounds,
                    )
                }
                lastSeenByLane[laneInt] = position
                readCountByLane[laneInt]++
                totalRead++
                if (readCountByLane[laneInt] > maxEntriesPerLane.toLong() || totalRead > maxTotalEntries.toLong()) {
                    return PersonalJournalConsumeResult.ResyncRequired(
                        scope = personalScope,
                        reason = ProjectionResyncReason.DeltaBudgetExceeded,
                        currentBounds = bounds,
                    )
                }

                val rawChangeSet = rows.getString(3)
                val committedAt = rows.getObject(4, OffsetDateTime::class.java)?.toKotlinInstantOrNull()
                val byteLen = rows.getLong(5)
                val byteLenWasNull = rows.wasNull()
                if (rawChangeSet == null || committedAt == null || byteLenWasNull) {
                    return PersonalJournalConsumeResult.ResyncRequired(
                        scope = personalScope,
                        reason = ProjectionResyncReason.JournalCorruption,
                        currentBounds = bounds,
                    )
                }
                val payloadFailure = checkEncodedPayloadBounds(rawChangeSet, byteLen)
                if (payloadFailure != null) {
                    return PersonalJournalConsumeResult.ResyncRequired(
                        scope = personalScope,
                        reason = payloadFailure,
                        currentBounds = bounds,
                    )
                }

                val key = JournalKey(scope = personalScope, lane = laneInt)
                val entry = try {
                    val decoded = JournalCodec.decode(key, rawChangeSet)
                    if (decoded.scope != personalScope) {
                        return PersonalJournalConsumeResult.ResyncRequired(
                            scope = personalScope,
                            reason = ProjectionResyncReason.JournalCorruption,
                            currentBounds = bounds,
                        )
                    }
                    CommittedPersonalChangeEntry(
                        position = AgentLanePosition(lane = lane, position = position),
                        changeSet = decoded,
                        committedAt = committedAt,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return PersonalJournalConsumeResult.ResyncRequired(
                        scope = personalScope,
                        reason = ProjectionResyncReason.JournalCorruption,
                        currentBounds = bounds,
                    )
                }
                entries.add(entry)
            }
        }
    }

    if (totalRead != totalExpected) {
        return PersonalJournalConsumeResult.ResyncRequired(
            scope = personalScope,
            reason = ProjectionResyncReason.JournalCorruption,
            currentBounds = bounds,
        )
    }
    for (lane in AgentProjectionLane.All) {
        val idx = lane.index
        if (lastSeenByLane[idx] != newWatermark[lane] || readCountByLane[idx] != expectedByLane[idx]) {
            return PersonalJournalConsumeResult.ResyncRequired(
                scope = personalScope,
                reason = ProjectionResyncReason.JournalCorruption,
                currentBounds = bounds,
            )
        }
    }

    return when (val folded = foldPersonalChangeEntries(owner = owner, entries = entries)) {
        is PersonalBatchFoldResult.Folded -> PersonalJournalConsumeResult.Consumed(
            owner = owner,
            range = continuity.range,
            bounds = bounds,
            entries = entries,
            folded = folded.batch,
        )
        is PersonalBatchFoldResult.ResyncRequired -> PersonalJournalConsumeResult.ResyncRequired(
            scope = personalScope,
            reason = folded.reason,
            currentBounds = bounds,
        )
    }
}

private fun readResourceWatermarkInternal(
    connection: Connection,
    tenantId: TenantId,
    caller: UserContext?,
): ResourceWatermarkReadResult {
    val principalValid = if (caller != null) {
        verifyRepeatableReadOnlyPersonalPrincipal(
            connection = connection,
            owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId),
            expectedRole = caller.role,
        )
    } else {
        verifyRepeatableReadOnlyTenantPrincipal(connection, tenantId)
    }
    if (!principalValid) {
        return ResourceWatermarkReadResult.TenantUnavailable(tenantId)
    }
    val resourceScope = ProjectionScope.TenantResource(tenantId)
    val bounds = readResourceLaneBoundsOrNull(connection, tenantId, resourceScope)
        ?: return ResourceWatermarkReadResult.RebuildResourceCoverageRequired(
            scope = resourceScope,
            reason = ProjectionResyncReason.JournalCorruption,
        )
    return ResourceWatermarkReadResult.Ready(tenantId = tenantId, bounds = bounds)
}

private fun consumeResourceChangesInternal(
    connection: Connection,
    tenantId: TenantId,
    caller: UserContext?,
    fromWatermark: ResourceWatermark,
    maxEntries: Int,
): ResourceJournalConsumeResult {
    require(maxEntries in 1..ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE) {
        "maxEntries must be in 1..${ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE} (got $maxEntries)."
    }

    val principalValid = if (caller != null) {
        verifyRepeatableReadOnlyPersonalPrincipal(
            connection = connection,
            owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId),
            expectedRole = caller.role,
        )
    } else {
        verifyRepeatableReadOnlyTenantPrincipal(connection, tenantId)
    }
    if (!principalValid) {
        return ResourceJournalConsumeResult.TenantUnavailable(tenantId)
    }

    val resourceScope = ProjectionScope.TenantResource(tenantId)
    val bounds = readResourceLaneBoundsOrNull(connection, tenantId, resourceScope)
        ?: return ResourceJournalConsumeResult.RebuildResourceCoverageRequired(
            scope = resourceScope,
            reason = ProjectionResyncReason.JournalCorruption,
        )

    val continuity = when (val check = verifyResourceWatermarkContinuity(previous = fromWatermark, bounds = bounds)) {
        is ResourceContinuityResult.Continuous -> check
        is ResourceContinuityResult.RebuildResourceCoverageRequired ->
            return ResourceJournalConsumeResult.RebuildResourceCoverageRequired(
                scope = resourceScope,
                reason = ProjectionResyncReason.LaneDiscontinuity,
                currentBounds = bounds,
                continuityFailure = check.reason,
            )
    }

    val currentWatermark = continuity.current
    if (!continuity.hasChanges) {
        return ResourceJournalConsumeResult.Consumed(
            tenantId = tenantId,
            previous = fromWatermark,
            current = currentWatermark,
            bounds = bounds,
            entries = emptyList(),
            folded = FoldedResourceChangeBatch(
                tenantId = tenantId,
                affectedByKind = emptyMap(),
                lastPosition = null,
            ),
        )
    }

    val expectedCount = currentWatermark.position - fromWatermark.position
    if (expectedCount > maxEntries.toLong()) {
        return ResourceJournalConsumeResult.RebuildResourceCoverageRequired(
            scope = resourceScope,
            reason = ProjectionResyncReason.DeltaBudgetExceeded,
            currentBounds = bounds,
        )
    }

    val resourceKey = JournalKey(scope = resourceScope, lane = ResourceLaneIndex)
    val entries = ArrayList<CommittedResourceChangeEntry>(expectedCount.toInt())
    var lastSeen = fromWatermark.position
    var readCount = 0L

    connection.prepareStatement(SelectResourceChangesSql).use { stmt ->
        stmt.setString(1, resourceKey.sqlScope)
        stmt.setLong(2, fromWatermark.position)
        stmt.setLong(3, currentWatermark.position)

        stmt.executeQuery().use { rows ->
            while (rows.next()) {
                val position = rows.getLong(1)
                if (rows.wasNull() ||
                    position < 1L ||
                    position <= lastSeen ||
                    position > currentWatermark.position ||
                    (position - lastSeen) != 1L
                ) {
                    return ResourceJournalConsumeResult.RebuildResourceCoverageRequired(
                        scope = resourceScope,
                        reason = ProjectionResyncReason.JournalCorruption,
                        currentBounds = bounds,
                    )
                }
                lastSeen = position
                readCount++
                if (readCount > maxEntries.toLong()) {
                    return ResourceJournalConsumeResult.RebuildResourceCoverageRequired(
                        scope = resourceScope,
                        reason = ProjectionResyncReason.DeltaBudgetExceeded,
                        currentBounds = bounds,
                    )
                }

                val rawChangeSet = rows.getString(2)
                val committedAt = rows.getObject(3, OffsetDateTime::class.java)?.toKotlinInstantOrNull()
                val byteLen = rows.getLong(4)
                val byteLenWasNull = rows.wasNull()
                if (rawChangeSet == null || committedAt == null || byteLenWasNull) {
                    return ResourceJournalConsumeResult.RebuildResourceCoverageRequired(
                        scope = resourceScope,
                        reason = ProjectionResyncReason.JournalCorruption,
                        currentBounds = bounds,
                    )
                }
                val payloadFailure = checkEncodedPayloadBounds(rawChangeSet, byteLen)
                if (payloadFailure != null) {
                    return ResourceJournalConsumeResult.RebuildResourceCoverageRequired(
                        scope = resourceScope,
                        reason = payloadFailure,
                        currentBounds = bounds,
                    )
                }

                val entry = try {
                    val decoded = JournalCodec.decode(resourceKey, rawChangeSet)
                    if (decoded.scope != resourceScope) {
                        return ResourceJournalConsumeResult.RebuildResourceCoverageRequired(
                            scope = resourceScope,
                            reason = ProjectionResyncReason.JournalCorruption,
                            currentBounds = bounds,
                        )
                    }
                    CommittedResourceChangeEntry(
                        position = ResourceWatermark(position),
                        changeSet = decoded,
                        committedAt = committedAt,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return ResourceJournalConsumeResult.RebuildResourceCoverageRequired(
                        scope = resourceScope,
                        reason = ProjectionResyncReason.JournalCorruption,
                        currentBounds = bounds,
                    )
                }
                entries.add(entry)
            }
        }
    }

    if (readCount != expectedCount || lastSeen != currentWatermark.position) {
        return ResourceJournalConsumeResult.RebuildResourceCoverageRequired(
            scope = resourceScope,
            reason = ProjectionResyncReason.JournalCorruption,
            currentBounds = bounds,
        )
    }

    return when (val folded = foldResourceChangeEntries(tenantId = tenantId, entries = entries)) {
        is ResourceBatchFoldResult.Folded -> ResourceJournalConsumeResult.Consumed(
            tenantId = tenantId,
            previous = fromWatermark,
            current = currentWatermark,
            bounds = bounds,
            entries = entries,
            folded = folded.batch,
        )
        is ResourceBatchFoldResult.RebuildResourceCoverageRequired ->
            ResourceJournalConsumeResult.RebuildResourceCoverageRequired(
                scope = resourceScope,
                reason = folded.reason,
                currentBounds = bounds,
            )
    }
}

private fun requireActiveTransaction(connection: Connection) {
    check(!connection.isClosed) {
        "Projection journal read requires an open JDBC connection."
    }
    check(!connection.autoCommit) {
        "Projection journal read requires an active caller-owned REPEATABLE READ READ ONLY transaction (autoCommit is true)."
    }
}

private fun requireRepeatableReadOnlySettings(
    isolation: String?,
    readOnly: String?,
) {
    check(isolation == "repeatable read" && readOnly == "on") {
        "Projection journal read requires a REPEATABLE READ READ ONLY transaction " +
            "(got transaction_isolation='$isolation', transaction_read_only='$readOnly')."
    }
}

private fun verifyRepeatableReadOnlyPersonalPrincipal(
    connection: Connection,
    owner: ProjectionOwner,
    expectedRole: TenantRole?,
): Boolean {
    requireActiveTransaction(connection)
    connection.prepareStatement(VerifyPersonalPrincipalSql).use { stmt ->
        stmt.setString(1, owner.tenantId.value)
        stmt.setString(2, owner.ownerUserId.value)
        stmt.executeQuery().use { rows ->
            check(rows.next()) { "Expected transaction and principal verification row." }
            requireRepeatableReadOnlySettings(
                isolation = rows.getString(1),
                readOnly = rows.getString(2),
            )
            val roleRaw = rows.getString(3) ?: return false
            val actualRole = parseTenantRoleOrNull(roleRaw) ?: return false
            return expectedRole == null || actualRole == expectedRole
        }
    }
}

private fun verifyRepeatableReadOnlyTenantPrincipal(
    connection: Connection,
    tenantId: TenantId,
): Boolean {
    requireActiveTransaction(connection)
    connection.prepareStatement(VerifyTenantPrincipalSql).use { stmt ->
        stmt.setString(1, tenantId.value)
        stmt.executeQuery().use { rows ->
            check(rows.next()) { "Expected transaction and tenant verification row." }
            requireRepeatableReadOnlySettings(
                isolation = rows.getString(1),
                readOnly = rows.getString(2),
            )
            val active = rows.getBoolean(3)
            return !rows.wasNull() && active
        }
    }
}

private fun readPersonalLaneBoundsOrNull(
    connection: Connection,
    owner: ProjectionOwner,
    personalScope: ProjectionScope.Personal,
): AgentWatermarkBounds? {
    val sqlScope = personalSqlScopeOrNull(personalScope) ?: return null
    val lanes = ArrayList<ProjectionLaneBounds>(AgentProjectionLane.COUNT)
    connection.prepareStatement(SelectLanesByScopeSql).use { stmt ->
        stmt.setString(1, sqlScope)
        stmt.executeQuery().use { rows ->
            var expectedLane = 0
            while (rows.next()) {
                val laneInt = rows.getInt(1)
                if (rows.wasNull() || laneInt != expectedLane || expectedLane >= AgentProjectionLane.COUNT) {
                    return null
                }
                val scopeKind = rows.getString(2)
                val tenantId = rows.getString(3)
                val ownerUserId = rows.getString(4)
                val tail = rows.getLong(5)
                val tailNull = rows.wasNull()
                val retainedFrom = rows.getLong(6)
                val retainedNull = rows.wasNull()
                if (scopeKind != PersonalScopeKind ||
                    tenantId != owner.tenantId.value ||
                    ownerUserId != owner.ownerUserId.value ||
                    tailNull ||
                    retainedNull ||
                    retainedFrom < 0L ||
                    tail < retainedFrom
                ) {
                    return null
                }
                lanes.add(ProjectionLaneBounds(retainedFrom = retainedFrom, tail = tail))
                expectedLane++
            }
            if (expectedLane != AgentProjectionLane.COUNT) {
                return null
            }
        }
    }
    return AgentWatermarkBounds.fromLanes(lanes)
}

private fun readResourceLaneBoundsOrNull(
    connection: Connection,
    tenantId: TenantId,
    resourceScope: ProjectionScope.TenantResource,
): ResourceLaneBounds? {
    val sqlScope = JournalKey(scope = resourceScope, lane = ResourceLaneIndex).sqlScope
    var result: ResourceLaneBounds? = null
    connection.prepareStatement(SelectLanesByScopeSql).use { stmt ->
        stmt.setString(1, sqlScope)
        stmt.executeQuery().use { rows ->
            while (rows.next()) {
                if (result != null) return null
                val laneInt = rows.getInt(1)
                if (rows.wasNull() || laneInt != ResourceLaneIndex) return null
                val scopeKind = rows.getString(2)
                val rowTenantId = rows.getString(3)
                val rowOwnerUserId = rows.getString(4)
                val tail = rows.getLong(5)
                val tailNull = rows.wasNull()
                val retainedFrom = rows.getLong(6)
                val retainedNull = rows.wasNull()
                if (scopeKind != TenantResourceScopeKind ||
                    rowTenantId != tenantId.value ||
                    rowOwnerUserId != null ||
                    tailNull ||
                    retainedNull ||
                    retainedFrom < 0L ||
                    tail < retainedFrom
                ) {
                    return null
                }
                result = ResourceLaneBounds(
                    retainedFrom = ResourceWatermark(retainedFrom),
                    tail = ResourceWatermark(tail),
                )
            }
        }
    }
    return result
}

private fun personalSqlScopeOrNull(personalScope: ProjectionScope.Personal): String? {
    val canonical = JournalKey(scope = personalScope, lane = 0).sqlScope
    for (laneIdx in 1 until AgentProjectionLane.COUNT) {
        if (JournalKey(scope = personalScope, lane = laneIdx).sqlScope != canonical) {
            return null
        }
    }
    return canonical
}

private fun checkEncodedPayloadBounds(
    rawChangeSet: String,
    pgOctetLength: Long,
): ProjectionResyncReason? {
    val maxBytes = ProjectionJournalLimits.MAX_CHANGE_SET_BYTES
    if (pgOctetLength > maxBytes.toLong()) {
        return ProjectionResyncReason.ChangeSetSizeLimitExceeded
    }
    if (pgOctetLength <= 0L) {
        return ProjectionResyncReason.JournalCorruption
    }
    val utf8Bytes = rawChangeSet.toByteArray(Charsets.UTF_8).size
    if (utf8Bytes > maxBytes) {
        return ProjectionResyncReason.ChangeSetSizeLimitExceeded
    }
    if (utf8Bytes <= 0 || utf8Bytes.toLong() != pgOctetLength) {
        return ProjectionResyncReason.JournalCorruption
    }
    return null
}

private fun OffsetDateTime.toKotlinInstantOrNull(): Instant {
    val javaInstant = toInstant()
    return Instant.fromEpochSeconds(javaInstant.epochSecond, javaInstant.nano)
}

private fun parseTenantRoleOrNull(raw: String): TenantRole? = when (raw) {
    "owner" -> TenantRole.Owner
    "admin" -> TenantRole.Admin
    "member" -> TenantRole.Member
    else -> null
}

private const val VerifyPersonalPrincipalSql: String = """
    SELECT
        pg_catalog.current_setting('transaction_isolation'),
        pg_catalog.current_setting('transaction_read_only'),
        (
            SELECT u.tenant_role
            FROM users u
            JOIN tenants t ON t.tenant_id = u.tenant_id
            WHERE u.tenant_id = ?
              AND u.user_id = ?
              AND u.deleting_at IS NULL
              AND t.deleting_at IS NULL
        )
"""

private const val VerifyTenantPrincipalSql: String = """
    SELECT
        pg_catalog.current_setting('transaction_isolation'),
        pg_catalog.current_setting('transaction_read_only'),
        EXISTS (
            SELECT 1
            FROM tenants t
            WHERE t.tenant_id = ?
              AND t.deleting_at IS NULL
        )
"""

private const val SelectLanesByScopeSql: String = """
    SELECT lane, scope_kind, tenant_id, owner_user_id, tail, retained_from
    FROM projection_lane
    WHERE scope = ?
    ORDER BY lane ASC
"""

private const val SelectPersonalChangesSql: String = """
    SELECT c.lane, c.position, c.change_set, c.committed_at, pg_catalog.octet_length(c.change_set)
    FROM (
        VALUES
            (0::smallint, ?::bigint, ?::bigint),
            (1::smallint, ?::bigint, ?::bigint),
            (2::smallint, ?::bigint, ?::bigint),
            (3::smallint, ?::bigint, ?::bigint),
            (4::smallint, ?::bigint, ?::bigint),
            (5::smallint, ?::bigint, ?::bigint),
            (6::smallint, ?::bigint, ?::bigint),
            (7::smallint, ?::bigint, ?::bigint)
    ) AS req(lane, from_pos, to_pos)
    JOIN projection_change c
      ON c.scope = ?
     AND c.lane = req.lane
     AND c.position > req.from_pos
     AND c.position <= req.to_pos
    WHERE req.to_pos > req.from_pos
    ORDER BY c.lane ASC, c.position ASC
"""

private const val SelectResourceChangesSql: String = """
    SELECT position, change_set, committed_at, pg_catalog.octet_length(change_set)
    FROM projection_change
    WHERE scope = ?
      AND lane = 0
      AND position > ?
      AND position <= ?
    ORDER BY position ASC
"""
