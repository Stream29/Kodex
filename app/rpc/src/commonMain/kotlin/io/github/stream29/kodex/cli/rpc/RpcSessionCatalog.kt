package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.application.contract.ApplicationSessionCatalog
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupReads
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn

internal class RpcCatalogReads(
    scope: CoroutineScope,
    private val global: GlobalRpc,
    override val environments: StateFlow<List<EnvironmentDescriptor>>,
) : SessionGroupReads {
    // Stream values are signals, not version comparisons. Reconnection can repeat the last value.
    private val changes = flow {
        var retryMillis = 1_000L
        while (true) {
            try {
                global.unifiedSessionCatalogNonce().collect {
                    retryMillis = 1_000L
                    emit(it)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Reconnect with a fresh initial signal. Catalog snapshots are never written here.
            }
            delay(retryMillis)
            retryMillis = (retryMillis * 2).coerceAtMost(8_000L)
        }
    }.shareIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)

    override fun unifiedSessionCatalogNonce() = changes
    override suspend fun listSessionGroups() = global.listSessionGroupHeads()
    override suspend fun listSessionsInGroup(query: UnifiedSessionGroupQuery) = global.listUnifiedSessionsInGroup(query)
    override suspend fun listTaskSessions(query: UnifiedTasksQuery) = global.listTaskSessions(query)
}

internal class RpcApplicationSessionCatalog(
    private val services: RpcServices,
    private val views: RpcSessionViews,
    reads: SessionGroupReads,
) : ApplicationSessionCatalog, SessionGroupReads by reads {

    override suspend fun isCurrentRoot(id: AgentId): Boolean = services.global.isRootAgent(id)

    override suspend fun open(id: AgentId, name: String?, environmentId: String) =
        views.openCatalogEntry(id, initialName = name, initialEnvironmentId = environmentId)

    override suspend fun rename(id: AgentId, name: String) {
        check(isCurrentRoot(id)) { "The original Session no longer exists." }
        val runtime = services.runtime
        runtime.keepAgentAlive(id)
        val settings = runtime.getLastCommitsIn(
            id, runtime.getCacheNonce(id), 0, Int.MAX_VALUE, setOf(AgentCommitType.SettingsSnapshot), 1,
        ).single().commit as KodexAgentSettings
        check(runtime.compareAndSetSettings(id, settings, settings.copy(name = name))) {
            "Session settings changed while renaming. Try again."
        }
    }
}
