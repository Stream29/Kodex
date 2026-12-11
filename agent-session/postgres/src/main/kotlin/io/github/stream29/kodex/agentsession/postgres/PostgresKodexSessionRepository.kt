package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agenteventbus.postgresAskUserAnswerTransaction
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.EventRouter
import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublisher
import io.github.stream29.kodex.agentsession.contract.DefaultKodexSessionRenewalInterval
import io.github.stream29.kodex.agentsession.contract.DefaultKodexSessionTtl
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.SessionCatalogNotifier
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventRouter as StorageEventRouter
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventRouterNotifications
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

public data class StoredSessionGroup(
    public val cwd: AgentCwd,
    public val latestUpdatedAt: Instant?,
    public val hasRunning: Boolean,
    public val hasUnarchived: Boolean,
)

public data class StoredSessionGroupPage(
    public val entries: List<KodexSessionEntry>,
    public val hiddenCount: Int,
)

/**
 * Opens a [PostgresKodexSessionRepository] borrowing caller-owned [database] (whose schema must
 * already be initialized and verified); closing this repository drains all open sessions without
 * closing [database] or the supplied runtime services. The host owns the EventRouter deadline and
 * outbox workers. If no runtime [eventRouter] is supplied, the repository owns the adapter's LISTEN job.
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
    emitCompletionInTransaction: (JdbcTransaction.(String, kotlinx.serialization.json.JsonElement) -> Unit)? = null,
    postgresEventRouter: StorageEventRouter = StorageEventRouter(database),
    eventRouter: EventRouter? = null,
    acpBridgeRegistry: AcpBridgeRegistry? = null,
    streamPublisher: TurnStreamPublisher? = null,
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
            val runtimeEvents = eventRouter ?: PostgresRuntimeEventRouter(
                database, postgresEventRouter, EventRouterNotifications(database, postgresEventRouter, scope),
            )
            PostgresKodexSessionRepository(
                scope = scope,
                database = database,
                dependencies = dependencies,
                turnStore = turnStore,
                dispatcher = dispatcher,
                catalogNotifier = catalogNotifier,
                emitCompletionInTransaction = emitCompletionInTransaction ?: postgresEventRouter::emitInTransaction,
                answerAskUser = postgresAskUserAnswerTransaction(postgresEventRouter::emitInTransaction, dependencies.clock),
                eventRouter = runtimeEvents,
                acpBridgeRegistry = acpBridgeRegistry,
                streamPublisher = streamPublisher,
                sessionTtl = sessionTtl,
                origin = timeSource.markNow(),
                onTurnActiveRenewal = onTurnActiveRenewal,
                turnRenewalInterval = turnRenewalInterval,
                onDeleteInTransaction = onDeleteInTransaction,
            )
        }
    }
}
