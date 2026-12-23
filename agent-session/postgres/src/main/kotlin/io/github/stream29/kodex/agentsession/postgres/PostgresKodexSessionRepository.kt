package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublisher
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.eventbus.contract.CatalogRefreshBus
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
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

public data class PostgresKodexSessionRepositoryDependencies(
    public val agent: KodexAgentDependencies,
    public val acpBridgeRegistry: AcpBridgeRegistry? = null,
    public val streamPublisher: TurnStreamPublisher? = null,
    public val executionReconfigureHooks: ExecutionReconfigureHooks = ExecutionReconfigureHooks.NoOp,
)

/**
 * Opens a [PostgresKodexSessionRepository] borrowing caller-owned [database] (whose schema must
 * already be initialized and verified). The host owns the Turn execution and wakeup workers
 * and stops them before closing this repository.
 *
 * [onDeleteInTransaction] runs before the root is deleted and returns a notification to run
 * after commit, in the finally block around [onTreeDeleted]. Custom callbacks must preserve
 * the cause of their failures and not propagate them as deletion rejections
 * (`SessionNotFound` or `RunningSubagentsPreventDeletion`), even after commit.
 */
public suspend fun CoroutineScope.PostgresKodexSessionRepository(
    database: PostgresDatabase,
    dependencies: KodexAgentDependencies,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
    onDeleteInTransaction: (tx: JdbcTransaction, rootAgentId: AgentId) -> (suspend () -> Unit) = { _, _ -> {} },
    onTreeDeleted: suspend (Set<AgentId>) -> Unit = {},
    catalogNotifier: CatalogRefreshBus = SessionGroupNonces(),
    acpBridgeRegistry: AcpBridgeRegistry? = null,
    streamPublisher: TurnStreamPublisher? = null,
    executionReconfigureHooks: ExecutionReconfigureHooks = ExecutionReconfigureHooks.NoOp,
    publishCatalogOnDelete: Boolean = true,
): PostgresKodexSessionRepository {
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
                onDeleteInTransaction = onDeleteInTransaction,
                onTreeDeleted = onTreeDeleted,
                publishCatalogOnDelete = publishCatalogOnDelete,
            )
        }
    }
}
