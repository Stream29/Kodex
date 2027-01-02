package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.postgres.DefaultPersonalWatermarkBatchSize
import io.github.stream29.kodex.agentsession.postgres.MaxPersonalWatermarkBatchSize
import io.github.stream29.kodex.agentsession.postgres.PersonalWatermarkReadResult
import io.github.stream29.kodex.agentsession.postgres.ProjectionWatermarkBatch
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermarkContinuityResult
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.verifyAgentWatermarkContinuity
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Read-only provider of the confirmed local personal watermark (`H_agent`) currently held by an
 * active owner reader/observer (§2.6).
 *
 * Returning `null` indicates that the local watermark is unknown or not yet initialized and must
 * never be treated as equal to PostgreSQL bounds. Implementations must not mutate or advance any
 * watermark during lookup.
 */
internal fun interface OwnerLocalWatermarkLookup {
    fun currentWatermarkOrNull(owner: ProjectionOwner): AgentWatermark?
}

/**
 * Evaluates whether an owner's batch watermark snapshot [readResult] requires scheduling personal RR
 * consumption against [localWatermark] (§2.6).
 *
 * Missing results, unknown local watermarks (`null`), unavailable/revoked principals, lane
 * corruption/missing rows (`ResyncRequired`), discontinuities (`trimmedGap` or `aheadOfTail`), and
 * any non-zero lane advance all return `true` so the real RR consumer handles them authoritatively.
 * Only a verified active principal with 8 intact continuous lanes and `localWatermark == tail`
 * returns `false`.
 */
internal fun ownerNeedsPersonalConsumption(
    localWatermark: AgentWatermark?,
    readResult: PersonalWatermarkReadResult?,
): Boolean {
    if (localWatermark == null || readResult == null) {
        return true
    }
    return when (readResult) {
        is PersonalWatermarkReadResult.PrincipalUnavailable -> true
        is PersonalWatermarkReadResult.ResyncRequired -> true
        is PersonalWatermarkReadResult.Ready -> when (
            val continuity = verifyAgentWatermarkContinuity(
                previous = localWatermark,
                bounds = readResult.bounds,
            )
        ) {
            is AgentWatermarkContinuityResult.ResyncRequired -> true
            is AgentWatermarkContinuityResult.Continuous -> continuity.hasChanges
        }
    }
}

/**
 * PostgreSQL adapter implementing [ProjectionOwnerWatermarkChecker] for [ProjectionOwnerScheduler]
 * (§2.6, U11).
 *
 * Delegates strictly to [ProjectionWatermarkBatch.readPersonalWatermarks] for the supplied active
 * registered owners in bounded batches, compares against [localWatermarkLookup] without storing or
 * advancing any second watermark copy, stays strictly independent of tenant resource lanes, and
 * propagates exceptions and coroutine cancellation unchanged.
 */
internal class PostgresOwnerWatermarkChecker(
    private val database: PostgresDatabase,
    private val localWatermarkLookup: OwnerLocalWatermarkLookup,
    private val batchSize: Int = DefaultPersonalWatermarkBatchSize,
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
) : ProjectionOwnerWatermarkChecker {
    init {
        require(batchSize in 1..MaxPersonalWatermarkBatchSize) {
            "batchSize must be in 1..$MaxPersonalWatermarkBatchSize, got $batchSize."
        }
    }

    override suspend fun checkOwners(owners: Set<ProjectionOwner>): Set<ProjectionOwner> {
        currentCoroutineContext().ensureActive()
        if (owners.isEmpty()) return emptySet()
        val snapshots = ProjectionWatermarkBatch.readPersonalWatermarks(
            database = database,
            owners = owners,
            batchSize = batchSize,
            dispatcher = dispatcher,
        )
        currentCoroutineContext().ensureActive()
        val dirtyOwners = LinkedHashSet<ProjectionOwner>()
        for (owner in owners) {
            val localWatermark = localWatermarkLookup.currentWatermarkOrNull(owner)
            if (ownerNeedsPersonalConsumption(localWatermark, snapshots[owner])) {
                dirtyOwners.add(owner)
            }
        }
        return dirtyOwners
    }
}
