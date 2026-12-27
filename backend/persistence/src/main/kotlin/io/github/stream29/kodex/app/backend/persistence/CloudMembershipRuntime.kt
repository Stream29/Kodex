package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.CatalogHintKeys
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.scheduler.postgres.hintCatalogAfterCommit
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.auth.AgentCliCredentialRegistry
import io.github.stream29.kodex.auth.MembershipRuntime
import io.github.stream29.kodex.auth.RemovalFence
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.DynamicEventRecordPayload
import io.github.stream29.kodex.eventbus.postgres.PostgresEventLedger
import java.time.ZoneOffset
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaInstant
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

private val removalLogger = KotlinLogging.logger {}

public class CloudMembershipRuntime(
    private val database: PostgresDatabase,
    private val turns: TurnStore,
    private val credentials: AgentCliCredentialRegistry,
    private val bridges: AcpBridgeRegistry,
    private val refreshCatalog: suspend () -> Unit,
    private val disconnectRevoked: suspend () -> Unit,
) : MembershipRuntime, MemberDeletionEffects {
    // A competing recovery must not delete the account and allow reuse of its ID between
    // checking the fence and revoking the user-wide Redis index. Agent IDs are never reused.
    private suspend fun targets(fence: RemovalFence, revoke: Boolean): Set<AgentId>? = database.withCancelableConnection(
        prepare = { jdbc ->
            jdbc.autoCommit = false
            jdbc.prepareStatement(
                """SELECT a.agent_id FROM users u LEFT JOIN agents a
                   ON (a.owner_user_id, a.tenant_id) = (u.user_id, u.tenant_id)
                   WHERE u.user_id = ? AND u.tenant_id = ? AND u.deleting_at = ? FOR SHARE OF u""",
            ).use { statement ->
                statement.setString(1, fence.owner.userId.value)
                statement.setString(2, fence.owner.tenantId.value)
                statement.setObject(3, fence.deletingAt.toJavaInstant().atOffset(ZoneOffset.UTC))
                statement.executeQuery().use { rows ->
                    if (!rows.next()) null else buildSet<AgentId> {
                        do {
                            val id = rows.getInt(1)
                            if (!rows.wasNull()) add(AgentId(id))
                        } while (rows.next())
                    }
                }
            }
        },
        afterPrepare = { jdbc, agents ->
            if (agents != null && revoke) {
                checkNotNull(withTimeoutOrNull(5.seconds) { credentials.revokeByUser(fence.owner.userId) })
            }
            jdbc.commit()
            agents
        },
    )

    override suspend fun revokeAndDisconnect(fence: RemovalFence) {
        val agents = targets(fence, revoke = true) ?: return
        disconnectRevoked()
        for (agent in agents) bridges.captureRetirement(agent).retire()
    }

    override suspend fun stopAndAwaitIdle(fence: RemovalFence) {
        val agents = targets(fence, revoke = false) ?: return
        // A timed-out drain must leave the durable fence in place for recovery.
        val drained = withTimeoutOrNull(60.seconds) {
            while (true) {
                val active = turns.listActiveAgents(agents)
                if (active.isEmpty()) break
                for (agent in active) {
                    val state = turns.getTurnState(agent) as? TurnState.Active ?: continue
                    turns.signalCancel(agent, state.leaseId)
                }
                delay(100)
            }
        }
        checkNotNull(drained) { "Member turns are still draining." }
    }

    override fun settle(
        tx: JdbcTransaction, fence: RemovalFence, agents: Set<AgentId>, pendingTargets: List<String>,
    ): suspend () -> Unit {
        val ledger = PostgresEventLedger(tx, fence.owner.tenantId)
        val deleted = DynamicEventRecordPayload(body = DynamicEventBody.TargetDeleted)
        val now = Clock.System.now()
        for (target in pendingTargets) check(ledger.emit(target, deleted, now))
        tx.hintCatalogAfterCommit(CatalogHintKeys.memberRemoved(fence.owner.tenantId, fence.owner.userId))
        return {
            refreshCatalog()
            for (agent in agents) {
                try {
                    withTimeout(2.seconds) { (turns as? RedisTurnStoreHandle)?.clearDeletedAgentWork(agent) }
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    removalLogger.warn(failure) { "Watchdog must clear deleted Agent $agent." }
                }
            }
        }
    }
}
