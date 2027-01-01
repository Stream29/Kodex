package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentruntime.contract.canDeferProgressNotesSilently
import io.github.stream29.kodex.agentruntime.contract.isCurrentProgressNote
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.PhysicalAgentSnapshot
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.physicalAgentsExist
import io.github.stream29.kodex.agentturn.redis.ManagedRetentionControlsSliceMaxLimit
import io.github.stream29.kodex.agentturn.redis.ManagedRetentionRedisSnapshot
import io.github.stream29.kodex.agentturn.redis.ManagedRetentionRetireResult
import io.github.stream29.kodex.agentturn.redis.ManagedRetentionScanDefaultCountHint
import io.github.stream29.kodex.agentturn.redis.ManagedRetentionWakeResult
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.app.backend.persistence.inspectManagedRetentionAgentSnapshot
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal const val ManagedRetentionMinScanIntervalMs: Long = 1_000L
internal const val ManagedRetentionChunkSize: Int = 64
internal const val ManagedRetentionMinBackoffMs: Long = 1_000L
internal const val ManagedRetentionMaxBackoffMs: Long = 30_000L
internal const val ManagedRetentionDiagnosticIntervalMs: Long = 60_000L
private const val MaxDiagnosticKeys: Int = 256

private data class PendingQueueScan(
    val agentId: AgentId,
    val version: String,
    val revertClock: RevertClock,
    var offset: Long = 0L,
)

private class RateLimitedRetentionDiagnostics(
    private val intervalMs: Long = ManagedRetentionDiagnosticIntervalMs,
    private val maxKeys: Int = MaxDiagnosticKeys,
) {
    private val lastReported = LinkedHashMap<String, TimeMark>()

    fun shouldReport(key: String, now: TimeMark = TimeSource.Monotonic.markNow()): Boolean {
        val previous = lastReported[key]
        if (previous != null && previous.elapsedNow().inWholeMilliseconds < intervalMs) {
            return false
        }
        lastReported.remove(key)
        lastReported[key] = now
        while (lastReported.size > maxKeys) {
            val iterator = lastReported.entries.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            } else {
                break
            }
        }
        return true
    }

    fun warn(key: String, failure: Throwable? = null, message: () -> String) {
        if (!shouldReport(key)) return
        if (failure != null) {
            serverLogger.warn(failure.forDiagnosticLog(), message)
        } else {
            serverLogger.warn(message)
        }
    }
}

/**
 * Starts the independent per-worker managed-retention scanner under [scope].
 *
 * Each worker maintains one Redis `SCAN` cursor (starting from `"0"` on restart), spaces steps
 * by at least [ManagedRetentionMinScanIntervalMs], processes deduplicated candidates in chunks
 * of at most [ManagedRetentionChunkSize], classifies via primary-DB physical batch/snapshot
 * reads, and schedules orphaned non-empty queues back into Watchdog without retiring watermarks.
 *
 * For physically deleted, idle candidates (no turn/state/claim/watchdog member and empty queue),
 * atomically revokes cold tickets and retires unchanged watermarks with invalidation notifications
 * in the same loop (L24).
 */
internal fun startManagedRetentionScanner(
    scope: CoroutineScope,
    database: PostgresDatabase,
    turnStore: RedisTurnStoreHandle,
    onStorageHandoff: () -> Unit = {},
): Job = scope.launch(CoroutineName("cloud-turn-managed-retention")) {
    val diagnostics = RateLimitedRetentionDiagnostics()
    var cursor = "0"
    var backoffMs = ManagedRetentionMinBackoffMs
    while (isActive) {
        val stepStart = TimeSource.Monotonic.markNow()
        try {
            val page = turnStore.scanManagedRetentionCandidates(
                cursor = cursor,
                countHint = ManagedRetentionScanDefaultCountHint,
            )
            if (page.skippedKeys > 0) {
                diagnostics.warn("skipped-keys") {
                    "Managed retention scan skipped ${page.skippedKeys} malformed key(s) under turn prefix."
                }
            }
            if (page.agentIds.isNotEmpty()) {
                val distinctIds = page.agentIds.distinct()
                for (chunk in distinctIds.chunked(ManagedRetentionChunkSize)) {
                    currentCoroutineContext().ensureActive()
                    processManagedRetentionChunk(
                        database = database,
                        turnStore = turnStore,
                        chunk = chunk,
                        diagnostics = diagnostics,
                    )
                }
            }
            cursor = if (page.finished) "0" else page.nextCursor
            backoffMs = ManagedRetentionMinBackoffMs
            val elapsedMs = stepStart.elapsedNow().inWholeMilliseconds
            val remainingMs = ManagedRetentionMinScanIntervalMs - elapsedMs
            if (remainingMs > 0L) {
                delay(remainingMs.milliseconds)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: StorageHandoff) {
            runCatching { onStorageHandoff() }
            break
        } catch (failure: Exception) {
            diagnostics.warn("scan-step-failure", failure) {
                "Managed retention scan step failed at cursor='$cursor'; backing off for ${backoffMs}ms."
            }
            delay(backoffMs.milliseconds)
            backoffMs = (backoffMs * 2L).coerceAtMost(ManagedRetentionMaxBackoffMs)
        }
    }
}

private suspend fun processManagedRetentionChunk(
    database: PostgresDatabase,
    turnStore: RedisTurnStoreHandle,
    chunk: List<AgentId>,
    diagnostics: RateLimitedRetentionDiagnostics,
) {
    val existingIds = database.physicalAgentsExist(chunk)
    val deferredQueue = ArrayDeque<PendingQueueScan>(chunk.size)

    for (agentId in chunk) {
        currentCoroutineContext().ensureActive()
        try {
            val snapshot = turnStore.inspectManagedRetentionCandidate(agentId)
            if (snapshot.typeMismatch || snapshot.versionCorrupt) {
                diagnostics.warn("redis-bad-item:${agentId.value}") {
                    "Managed retention isolated candidate agent=${agentId.value} due to " +
                        "typeMismatch=${snapshot.typeMismatch} versionCorrupt=${snapshot.versionCorrupt}."
                }
                continue
            }
            if (agentId !in existingIds) {
                handleDeletedCandidate(
                    turnStore = turnStore,
                    snapshot = snapshot,
                    diagnostics = diagnostics,
                )
                continue
            }
            if (!snapshot.isOrphanedNonEmptyCandidate) {
                continue
            }
            val version = snapshot.controlsVersion
            if (version == null) {
                diagnostics.warn("missing-version:${agentId.value}") {
                    "Managed retention isolated non-empty queue without controls_ver for agent=${agentId.value}."
                }
                continue
            }
            when (val pg = inspectManagedRetentionAgentSnapshot(database, agentId)) {
                PhysicalAgentSnapshot.Missing -> {
                    wakeOrphanedCandidate(turnStore, agentId, version, diagnostics)
                }
                PhysicalAgentSnapshot.OwnerDeleting -> {
                    // Wait for physical deletion without scanning the queue or synthesizing work.
                }
                is PhysicalAgentSnapshot.Active -> {
                    if (pg.state.canDeferProgressNotesSilently()) {
                        deferredQueue.addLast(PendingQueueScan(agentId, version, pg.revertClock))
                    } else {
                        wakeOrphanedCandidate(turnStore, agentId, version, diagnostics)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (handoff: StorageHandoff) {
            throw handoff
        } catch (failure: PostgresFailure) {
            if (failure.kind == PostgresErrorKind.InsufficientPrivilege ||
                failure.kind == PostgresErrorKind.ReadOnlySqlTransaction
            ) {
                throw failure
            }
            diagnostics.warn("pg-item-failure:${agentId.value}", failure) {
                "Managed retention failed PG inspection for agent=${agentId.value}; retaining candidate."
            }
        } catch (failure: Exception) {
            diagnostics.warn("item-failure:${agentId.value}", failure) {
                "Managed retention isolated candidate agent=${agentId.value} after error."
            }
        }
    }

    drainDeferredProgressScans(
        database = database,
        turnStore = turnStore,
        queue = deferredQueue,
        diagnostics = diagnostics,
    )
}

private suspend fun handleDeletedCandidate(
    turnStore: RedisTurnStoreHandle,
    snapshot: ManagedRetentionRedisSnapshot,
    diagnostics: RateLimitedRetentionDiagnostics,
) {
    when {
        snapshot.isIdleWatermarkCandidate -> {
            retireDeletedWatermarks(turnStore, snapshot, diagnostics)
        }
        snapshot.isOrphanedNonEmptyCandidate -> {
            val version = snapshot.controlsVersion
            if (version == null) {
                diagnostics.warn("deleted-missing-version:${snapshot.agentId.value}") {
                    "Managed retention isolated deleted non-empty queue without controls_ver for agent=${snapshot.agentId.value}."
                }
                return
            }
            wakeOrphanedCandidate(turnStore, snapshot.agentId, version, diagnostics)
        }
    }
}

private suspend fun drainDeferredProgressScans(
    database: PostgresDatabase,
    turnStore: RedisTurnStoreHandle,
    queue: ArrayDeque<PendingQueueScan>,
    diagnostics: RateLimitedRetentionDiagnostics,
) {
    while (queue.isNotEmpty()) {
        currentCoroutineContext().ensureActive()
        val scan = queue.removeFirst()
        try {
            val slice = turnStore.sliceManagedRetentionControls(
                agentId = scan.agentId,
                offset = scan.offset,
                limit = ManagedRetentionControlsSliceMaxLimit,
                expectedVersion = scan.version,
            )
            if (slice.typeMismatch || slice.versionCorrupt) {
                diagnostics.warn("slice-bad-item:${scan.agentId.value}") {
                    "Managed retention isolated candidate agent=${scan.agentId.value} during queue slice: " +
                        "typeMismatch=${slice.typeMismatch} versionCorrupt=${slice.versionCorrupt}."
                }
                continue
            }
            if (slice.versionChanged || slice.totalLength <= 0L) {
                continue
            }
            val needsAttention = slice.entries.any { !it.isCurrentProgressNote(scan.revertClock) }
            if (needsAttention) {
                wakeOrphanedCandidate(turnStore, scan.agentId, scan.version, diagnostics)
                continue
            }
            if (slice.nextOffset >= slice.totalLength) {
                when (val finalPg = inspectManagedRetentionAgentSnapshot(database, scan.agentId)) {
                    PhysicalAgentSnapshot.Missing -> {
                        wakeOrphanedCandidate(turnStore, scan.agentId, scan.version, diagnostics)
                    }
                    PhysicalAgentSnapshot.OwnerDeleting -> {
                        // Wait for physical deletion.
                    }
                    is PhysicalAgentSnapshot.Active -> {
                        if (!finalPg.state.canDeferProgressNotesSilently()) {
                            wakeOrphanedCandidate(turnStore, scan.agentId, scan.version, diagnostics)
                        }
                        // If revertClock changed while still deferrable, abandon this round so
                        // the next scan re-evaluates queued ProgressNotes against the new clock.
                    }
                }
            } else if (slice.entries.isNotEmpty()) {
                scan.offset = slice.nextOffset
                queue.addLast(scan)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (handoff: StorageHandoff) {
            throw handoff
        } catch (failure: PostgresFailure) {
            if (failure.kind == PostgresErrorKind.InsufficientPrivilege ||
                failure.kind == PostgresErrorKind.ReadOnlySqlTransaction
            ) {
                throw failure
            }
            diagnostics.warn("slice-pg-failure:${scan.agentId.value}", failure) {
                "Managed retention failed final PG re-check for agent=${scan.agentId.value}; retaining candidate."
            }
        } catch (failure: Exception) {
            diagnostics.warn("slice-failure:${scan.agentId.value}", failure) {
                "Managed retention isolated candidate agent=${scan.agentId.value} during queue rotation."
            }
        }
    }
}

private suspend fun retireDeletedWatermarks(
    turnStore: RedisTurnStoreHandle,
    snapshot: ManagedRetentionRedisSnapshot,
    diagnostics: RateLimitedRetentionDiagnostics,
) {
    when (
        turnStore.retireDeletedWatermarksIfUnchanged(
            agentId = snapshot.agentId,
            expectedControlsVersion = snapshot.controlsVersion,
            expectedHead = snapshot.headValue,
        )
    ) {
        ManagedRetentionRetireResult.Retired,
        ManagedRetentionRetireResult.Skipped,
        ManagedRetentionRetireResult.ValueChanged,
        -> Unit
        ManagedRetentionRetireResult.TypeOrVersionError -> {
            diagnostics.warn("retire-bad-item:${snapshot.agentId.value}") {
                "Managed retention watermark retirement rejected for agent=${snapshot.agentId.value} " +
                    "due to type or version error."
            }
        }
    }
}

private suspend fun wakeOrphanedCandidate(
    turnStore: RedisTurnStoreHandle,
    agentId: AgentId,
    expectedVersion: String,
    diagnostics: RateLimitedRetentionDiagnostics,
) {
    when (turnStore.wakeOrphanedControlsIfUnchanged(agentId, expectedVersion)) {
        ManagedRetentionWakeResult.Woken,
        ManagedRetentionWakeResult.Skipped,
        ManagedRetentionWakeResult.VersionChanged,
        -> Unit
        ManagedRetentionWakeResult.TypeOrVersionError -> {
            diagnostics.warn("wake-bad-item:${agentId.value}") {
                "Managed retention wake rejected for agent=${agentId.value} due to type or version error."
            }
        }
    }
}
