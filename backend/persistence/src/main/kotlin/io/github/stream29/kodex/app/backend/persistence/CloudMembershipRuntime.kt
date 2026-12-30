package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.AcpRetirement
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.CatalogHintKeys
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.scheduler.postgres.hintCatalogAfterCommit
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.agentturn.redis.listActiveAgentsForDrain
import io.github.stream29.kodex.auth.AgentCliCredentialRegistry
import io.github.stream29.kodex.auth.MembershipRuntime
import io.github.stream29.kodex.auth.RemovalFence
import java.sql.ResultSet
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaInstant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

private val removalLogger = KotlinLogging.logger {}

private const val FenceSuffix =
    "WHERE u.user_id = ? AND u.tenant_id = ? AND u.deleting_at = ? FOR SHARE OF u"

private const val FenceAgentsSql =
    """SELECT a.agent_id FROM users u LEFT JOIN agents a
       ON (a.owner_user_id, a.tenant_id) = (u.user_id, u.tenant_id)
       $FenceSuffix"""

private const val FenceExistsSql =
    "SELECT 1 FROM users u $FenceSuffix"

public class CloudMembershipRuntime(
    private val database: PostgresDatabase,
    private val turns: RedisTurnStoreHandle,
    private val credentials: AgentCliCredentialRegistry,
    private val bridges: AcpBridgeRegistry,
    private val refreshCatalog: suspend () -> Unit,
    private val disconnectRevoked: suspend () -> Unit,
) : MembershipRuntime, MemberDeletionEffects {
    // Shared across concurrent removals; callers without a permit run the next agent inline.
    private val extraCleanupSlots = Semaphore(3)

    // A competing recovery must not delete the account and allow reuse of its ID between
    // checking the fence and revoking the user-wide Redis index. Agent IDs are never reused.
    private suspend fun <T> queryFence(
        fence: RemovalFence,
        sql: String,
        read: (ResultSet) -> T,
        beforeCommit: suspend (T) -> Unit = {},
    ): T = database.withCancelableConnection(
        prepare = { jdbc ->
            jdbc.autoCommit = false
            jdbc.prepareStatement(sql).use { statement ->
                statement.setString(1, fence.owner.userId.value)
                statement.setString(2, fence.owner.tenantId.value)
                statement.setObject(3, fence.deletingAt.toJavaInstant().atOffset(ZoneOffset.UTC))
                statement.executeQuery().use(read)
            }
        },
        afterPrepare = { jdbc, value ->
            beforeCommit(value)
            jdbc.commit()
            value
        },
    )

    private suspend fun stopPass(agents: Set<AgentId>): Boolean {
        val active = turns.listActiveAgentsForDrain(agents)
        if (active.isEmpty()) return true
        for (agent in active) {
            val state = turns.getTurnState(agent) as? TurnState.Active ?: continue
            if (state.phase is TurnPhase.Cancelling) continue
            turns.signalCancel(agent, state.leaseId)
        }
        return false
    }

    override suspend fun revokeAndStop(fence: RemovalFence, waitForIdle: Boolean): Boolean {
        val agents = queryFence(
            fence = fence,
            sql = FenceAgentsSql,
            read = { rows ->
                if (!rows.next()) null else buildSet<AgentId> {
                    do {
                        val id = rows.getInt(1)
                        if (!rows.wasNull()) add(AgentId(id))
                    } while (rows.next())
                }
            },
            beforeCommit = { targets ->
                if (targets != null) {
                    checkNotNull(withTimeoutOrNull(5.seconds) { credentials.revokeByUser(fence.owner.userId) })
                }
            },
        )
        if (agents != null) {
            var earlyStopFailure: Exception? = null
            if (!waitForIdle && agents.isNotEmpty()) {
                try {
                    stopPass(agents)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    earlyStopFailure = failure
                }
            }
            try {
                disconnectRevoked()
                coroutineScope {
                    for (window in agents.asSequence().chunked(4)) {
                        ensureActive()
                        val lookups = window.map { agent ->
                            async {
                                try {
                                    Result.success(bridges.captureRetirement(agent))
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    Result.failure<AcpRetirement>(failure)
                                }
                            }
                        }
                        for (lookup in lookups) {
                            ensureActive()
                            val result = lookup.await()
                            ensureActive()
                            result.getOrThrow().retire()
                        }
                    }
                    ensureActive()
                }
            } catch (failure: Throwable) {
                if (earlyStopFailure != null && failure !== earlyStopFailure) {
                    failure.addSuppressed(earlyStopFailure)
                }
                throw failure
            }
            if (earlyStopFailure != null) {
                currentCoroutineContext().ensureActive()
                throw earlyStopFailure
            }
        }
        val matched = queryFence(
            fence = fence,
            sql = FenceExistsSql,
            read = ResultSet::next,
        )
        if (!matched || agents == null) return true
        // Invalidate all fenced lease-start tokens before the final stop pass or 60s drain timeout.
        // Any failure, timeout, or cancellation leaves the durable fence in place for recovery.
        turns.invalidateLeaseStarts(agents)
        currentCoroutineContext().ensureActive()
        if (!waitForIdle) {
            return stopPass(agents)
        }
        // A timed-out drain must leave the durable fence in place for recovery.
        val drained = withTimeoutOrNull(60.seconds) {
            while (!stopPass(agents)) {
                delay(100)
            }
        }
        checkNotNull(drained) { "Member turns are still draining." }
        return true
    }

    override fun prepareCleanup(
        tx: JdbcTransaction, fence: RemovalFence, agents: Set<AgentId>,
    ): suspend () -> Unit {
        tx.hintCatalogAfterCommit(CatalogHintKeys.memberRemoved(fence.owner.tenantId, fence.owner.userId))
        return {
            refreshCatalog()
            coroutineScope {
                suspend fun clearOne(agent: AgentId) {
                    try {
                        withTimeout(2.seconds) {
                            currentCoroutineContext().ensureActive()
                            turns.clearDeletedAgentWork(agent)
                        }
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        removalLogger.warn(failure) { "Watchdog must clear deleted Agent $agent." }
                    }
                }
                for (agent in agents) {
                    ensureActive()
                    if (extraCleanupSlots.tryAcquire()) {
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                clearOne(agent)
                            } finally {
                                extraCleanupSlots.release()
                            }
                        }
                    } else {
                        clearOne(agent)
                    }
                }
            }
        }
    }
}
