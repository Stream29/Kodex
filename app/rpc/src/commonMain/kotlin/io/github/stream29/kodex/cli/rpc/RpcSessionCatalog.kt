package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.application.contract.ApplicationSessionCatalog
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.flow.StateFlow

internal class RpcApplicationSessionCatalog(
    private val services: RpcServices,
    private val views: RpcSessionViews,
    override val environments: StateFlow<List<EnvironmentDescriptor>> = views.environments,
) : ApplicationSessionCatalog {
    override fun getSessionGroupsNonceFlow() = services.global.getSessionGroupsNonceFlow()
    override suspend fun listSessionGroups() = services.global.listSessionGroups()
    override fun getSessionGroupNonceFlow(cwd: String?, environmentId: String) =
        services.global.getSessionGroupNonceFlow(cwd, environmentId)
    override suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String,
    ) = services.global.listSessionsInGroup(cwd, includeArchived, limit, environmentId)

    override suspend fun isCurrentRoot(entry: SessionCatalogEntry): Boolean =
        services.global.isRootAgent(entry.rootAgentId)

    override suspend fun open(entry: SessionCatalogEntry) =
        views.openCatalogEntry(entry.rootAgentId, initialName = entry.name, initialEnvironmentId = entry.environmentId)

    override suspend fun rename(entry: SessionCatalogEntry, name: String) {
        check(isCurrentRoot(entry)) { "The original Session no longer exists." }
        val id = entry.rootAgentId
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
