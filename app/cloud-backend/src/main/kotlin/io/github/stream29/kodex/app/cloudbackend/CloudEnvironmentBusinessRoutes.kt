package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.requireWriteOwner
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.shell.ShellCatalogService

internal suspend fun EnvironmentInventory.requireEnvironment(
    caller: UserContext, id: EnvironmentId, expected: ResourceOwner? = null,
) {
    val owner = bindEnvironment(caller, id)?.owner
    if (owner == null || expected != null && owner != expected) {
        rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)
    }
}

internal fun CloudBusinessRoutes.registerEnvironmentDomains(
    admission: CloudAdmission,
    inventory: EnvironmentInventory,
    bridge: CloudEnvironmentRuntimeBridge,
    shells: ShellCatalogService,
) {
    suspend fun <T> CloudBusinessCall.environmentWrite(
        id: EnvironmentId, scope: ResourceScope?, write: suspend (ResourceOwner) -> T,
    ): T = globalOutcome {
        admission.run {
            val owner = identity.user.requireWriteOwner(scope)
            inventory.requireEnvironment(identity.user, id, owner)
            write(owner)
        }
    }

    stream(G.getEnvironmentsFlow) { _, _ -> admission.read { inventory.observe(identity.user) } }
    unary(G.revokeEnvironment) { _, b ->
        environmentWrite(b.environmentId, b.scope) { owner -> inventory.revoke(identity.user, owner, b.environmentId) }
    }
    unary(G.renameEnvironment) { _, b ->
        environmentWrite(b.environmentId, b.scope) { owner ->
            inventory.renameChecked(identity.user, owner, b.environmentId, b.displayName)
        }
    }
    unary(G.listEnvironmentShells) { p, _ ->
        admission.read {
            inventory.requireEnvironment(identity.user, p.environmentId)
            shells.list(p.environmentId)
        }
    }
    unary(G.upsertEnvironmentShell) { _, b -> environmentWrite(b.environmentId, b.scope) { owner -> shells.upsert(owner, b) } }
    unary(G.deleteEnvironmentShell) { _, b ->
        environmentWrite(b.environmentId, b.scope) { owner -> shells.removeDerived(owner, b) }
    }
    unary(G.refreshEnvironmentShells) { p, b ->
        environmentWrite(p.environmentId, b.scope) { owner -> daemon { shells.refresh(p.environmentId, owner) } }
    }

    unary(G.validateEnvironmentDirectory) { p, query ->
        admission.read {
            inventory.requireEnvironment(identity.user, p.environmentId)
            daemon { EnvironmentFileSystem.validateDirectory(bridge.currentHub()?.channel, p.environmentId.value, query) }
        }
    }
    unary(G.listEnvironmentEntries) { p, query ->
        admission.read {
            inventory.requireEnvironment(identity.user, p.environmentId)
            val channel = bridge.currentHub()?.channel
            daemon { EnvironmentFileSystem.listEntries(channel, p.environmentId.value, query) { bridge.currentHub()?.channel === channel } }
        }
    }
    unary(G.openEnvironmentFileLocally) { p, query ->
        admission.run {
            inventory.requireEnvironment(identity.user, p.environmentId)
            daemon { EnvironmentFileSystem.bind(bridge.currentHub()?.channel, p.environmentId.value).openFileLocally(query) }
        }
    }
}
