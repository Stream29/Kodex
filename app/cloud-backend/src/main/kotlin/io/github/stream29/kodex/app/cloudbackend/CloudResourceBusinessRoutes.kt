package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.requireWriteOwner
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G

internal fun ProviderManager.requireProviderScope(
    caller: UserContext,
    id: String,
    scope: ResourceScope?,
): ResourceOwner {
    val owner = caller.requireWriteOwner(scope)
    if (list(caller).none { it.id == id && it.owner == owner }) rejectBusiness(BusinessErrorCode.CREDENTIAL_NOT_FOUND)
    return owner
}

internal suspend fun AcpClientConfigService.requireClientScope(caller: UserContext, id: String, scope: ResourceScope?) {
    val owner = caller.requireWriteOwner(scope)
    if (bindClientConfig(caller, id)?.owner != owner) rejectBusiness(BusinessErrorCode.ACP_CLIENT_NOT_FOUND)
}

internal fun CloudBusinessRoutes.registerResourceDomains(
    admission: CloudAdmission,
    providers: ProviderManager,
    acp: AcpClientConfigService,
    usage: AcpAccountUsageStore,
) {
    suspend fun <T> CloudBusinessCall.providerWrite(
        id: String,
        scope: ResourceScope?,
        write: suspend (UserContext, ResourceOwner) -> T,
    ): T =
        globalOutcome {
            admission.run {
                val owner = providers.requireProviderScope(identity.user, id, scope)
                write(identity.user, owner)
            }
        }

    stream(G.getProvidersFlow) { _, _ -> admission.read { providers.providersFlow(identity.user) } }
    unary(G.upsertApiKeyProvider) { _, b ->
        identity.user.requireWriteOwner(b.scope)
        globalOutcome { admission.run { providers.upsertApiKey(identity.user, b) } }
    }
    unary(G.updateProvider) { _, b ->
        identity.user.requireWriteOwner(b.scope)
        globalOutcome { admission.run { providers.update(identity.user, b) } }
    }
    unary(G.deleteProvider) { _, b ->
        providerWrite(b.providerId, b.scope) { user, owner -> providers.delete(user, owner, b.providerId) }
    }
    unary(G.testProviderConnection) { _, b ->
        providerWrite(b.providerId, b.scope) { user, owner -> providers.testConnection(user, owner, b.providerId) }
    }
    stream(G.getProviderCatalogsFlow) { _, _ -> admission.read { providers.catalog(identity.user).catalogsFlow } }
    unary(G.refreshProviderModelCatalog) { _, b ->
        if (b.providerId.isBlank()) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        providerWrite(b.providerId, b.scope) { user, owner ->
            providers.catalog(user).refreshModelCatalog(b.providerId, owner)
        }
    }
    unary(G.getProviderAccountUsage) { p, _ ->
        globalOutcome { admission.read { providers.catalog(identity.user).getProviderAccountUsage(p.providerId) } }
    }
    unary(G.refreshProviderAccountUsage) { p, b ->
        providerWrite(p.providerId, b.scope) { user, owner ->
            providers.catalog(user).refreshAccountUsage(p.providerId, owner)
        }
    }
    unary(G.consumeProviderUsageReset) { p, b ->
        if (b.creditId.isBlank()) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        providerWrite(p.providerId, b.scope) { user, owner ->
            providers.catalog(user).consumeUsageReset(p.providerId, owner, b.creditId)
        }
    }

    unary(G.listAcpClientConfigs) { _, _ -> admission.read { acp.listClientConfigs(identity.user) } }
    unary(G.upsertAcpClientConfig) { _, b ->
        val user = identity.user
        val owner = user.requireWriteOwner(b.scope)
        globalOutcome {
            admission.run { acp.upsertChecked(user, owner, b.id, b.name, b.environmentId, b.command, b.args, b.defaults) }
        }
    }
    unary(G.deleteAcpClientConfig) { _, b ->
        val user = identity.user
        globalOutcome { admission.run { acp.deleteClientConfig(user, user.requireWriteOwner(b.scope), b.id) } }
    }
    unary(G.probeAcpClientConfigOptions) { _, b ->
        globalOutcome {
            admission.run {
                acp.requireClientScope(identity.user, b.id, b.scope)
                acp.probeChecked(identity.user, b.id, b.cwd)
            }
        }
    }
    unary(G.getAcpClientAccountUsage) { p, _ ->
        globalOutcome { admission.run(cancelWithCaller = true) { usage.readUsage(identity.user, p.clientId) } }
    }
    unary(G.refreshAcpClientAccountUsage) { p, b ->
        globalOutcome {
            admission.run {
                acp.requireClientScope(identity.user, p.clientId, b.scope)
                usage.refreshChecked(identity.user, p.clientId, b.maxAgeSeconds)
            }
        }
    }
}
