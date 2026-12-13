package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agenteventbus.postgresAskUserAnswerTransaction
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublisher
import io.github.stream29.kodex.agentsession.contract.DefaultKodexSessionRenewalInterval
import io.github.stream29.kodex.agentsession.contract.DefaultKodexSessionTtl
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.SessionCatalogNotifier
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.requireKodexPostgresSchema
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.closeOnFailure
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.TimeSource

public data class StoredSessionGroupPartition(
    public val hasRunning: Boolean,
    public val hasError: Boolean,
    public val latestUpdatedAt: Instant?,
)

public data class StoredSessionGroup(
    public val cwd: AgentCwd,
    public val latestUpdatedAt: Instant?,
    public val hasRunning: Boolean,
    public val hasUnarchived: Boolean,
    public val hasError: Boolean = false,
    public val partitions: Map<SessionLifecycleKind, StoredSessionGroupPartition> = emptyMap(),
)

public data class StoredSessionGroupPage(
    public val entries: List<KodexSessionEntry>,
    public val hiddenCount: Int,
)

public data class PostgresKodexSessionRepositoryDependencies(
    public val agent: KodexAgentDependencies,
    public val acpBridgeRegistry: AcpBridgeRegistry? = null,
    public val streamPublisher: TurnStreamPublisher? = null,
    public val executionReconfigureHooks: ExecutionReconfigureHooks = ExecutionReconfigureHooks.NoOp,
)

/**
 * Opens a [PostgresKodexSessionRepository] borrowing caller-owned [database] (whose schema must
 * already be initialized and verified); closing this repository drains all open sessions without
 * closing [database] or the supplied runtime services. The host owns the wakeup outbox worker.
 */
public suspend fun CoroutineScope.PostgresKodexSessionRepository(
    database: PostgresDatabase,
    dependencies: KodexAgentDependencies,
    sessionTtl: Duration = DefaultKodexSessionTtl,
    timeSource: TimeSource = TimeSource.Monotonic,
    onTurnActiveRenewal: suspend () -> Unit = {},
    turnRenewalInterval: () -> Duration = { DefaultKodexSessionRenewalInterval },
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
    onDeleteInTransaction: (tx: JdbcTransaction, rootAgentId: AgentId) -> (suspend () -> Unit) = { _, _ -> {} },
    catalogNotifier: SessionCatalogNotifier = SessionGroupNonces(),
    acpBridgeRegistry: AcpBridgeRegistry? = null,
    streamPublisher: TurnStreamPublisher? = null,
    executionReconfigureHooks: ExecutionReconfigureHooks = ExecutionReconfigureHooks.NoOp,
): PostgresKodexSessionRepository {
    require(sessionTtl.isPositive()) { "sessionTtl must be positive: $sessionTtl" }
    val turnStore = requireNotNull(dependencies.turnStore) {
        "PostgresKodexSessionRepository requires an explicit TurnStore in KodexAgentDependencies."
    }
    return supervisorChildScope().closeOnFailure(CoroutineScope::cancelAndJoin) { scope ->
        withContext(dispatcher) {
            requireKodexPostgresSchema(database)
            currentCoroutineContext().ensureActive()
            scope.coroutineContext.ensureActive()
            PostgresKodexSessionRepository(
                scope = scope,
                database = database,
                dependencies = PostgresKodexSessionRepositoryDependencies(
                    dependencies, acpBridgeRegistry, streamPublisher, executionReconfigureHooks,
                ),
                turnStore = turnStore,
                dispatcher = dispatcher,
                catalogNotifier = catalogNotifier,
                answerAskUser = postgresAskUserAnswerTransaction(
                    clock = dependencies.clock,
                    onAfterCommit = turnStore::publishHead,
                ),
                sessionTtl = sessionTtl,
                origin = timeSource.markNow(),
                onTurnActiveRenewal = onTurnActiveRenewal,
                turnRenewalInterval = turnRenewalInterval,
                onDeleteInTransaction = onDeleteInTransaction,
            )
        }
    }
}
