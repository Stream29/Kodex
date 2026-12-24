package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentruntime.contract.AgentRuntimeFactory
import io.github.stream29.kodex.agentturn.contract.TurnStore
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
import kotlin.time.Clock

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
    turnStore: TurnStore,
    clock: Clock,
    runtimeFactory: AgentRuntimeFactory,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
    onDeleteInTransaction: (tx: JdbcTransaction, rootAgentId: AgentId) -> (suspend () -> Unit) = { _, _ -> {} },
    onTreeDeleted: suspend (Set<AgentId>) -> Unit = {},
    catalogNotifier: CatalogRefreshBus = SessionGroupNonces(),
    publishCatalogOnDelete: Boolean = true,
): PostgresKodexSessionRepository {
    return supervisorChildScope().closeOnFailure(CoroutineScope::cancelAndJoin) { scope ->
        withContext(dispatcher) {
            requireKodexPostgresSchema(database)
            currentCoroutineContext().ensureActive()
            scope.coroutineContext.ensureActive()
            PostgresKodexSessionRepository(
                scope = scope,
                database = database,
                clock = clock,
                runtimeFactory = runtimeFactory,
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
