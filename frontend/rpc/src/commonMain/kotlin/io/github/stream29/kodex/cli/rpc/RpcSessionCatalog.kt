package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogInvalidationSource
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupReads
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn

internal fun sharedCatalogChanges(
    scope: CoroutineScope,
    global: GlobalBusiness,
    notifications: RpcReconnectNotifications,
): SharedFlow<Long> = resilientRpcFlow(
    "Session catalog", global::unifiedSessionCatalogNonce, notifications,
    route = GlobalBusinessRoutes.unifiedSessionCatalogNonce,
).shareCatalogRevisions(scope)

internal fun Flow<Long>.shareCatalogRevisions(scope: CoroutineScope): SharedFlow<Long> {
    // Number frames before sharing so only a true replay repeats its revision.
    var revision = 0L
    return map { ++revision }
        .shareIn(scope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), replay = 1)
}

internal class RpcCatalogReads(
    private val global: GlobalBusiness,
    override val environments: StateFlow<List<EnvironmentDescriptor>>,
    private val invalidations: CatalogInvalidationSource,
) : SessionGroupReads {
    // New frontends never subscribe to G87; keep an idle shared flow only for interface compatibility.
    private val unusedChanges = MutableSharedFlow<Long>().asSharedFlow()
    override fun unifiedSessionCatalogNonce() = unusedChanges
    override fun catalogInvalidations(): CatalogInvalidationSource = invalidations
    override suspend fun readCatalog(query: CatalogReadQuery) = global.readCatalog(query)
    override suspend fun listTaskSessions(query: UnifiedTasksQuery) = global.listTaskSessions(query)
}
