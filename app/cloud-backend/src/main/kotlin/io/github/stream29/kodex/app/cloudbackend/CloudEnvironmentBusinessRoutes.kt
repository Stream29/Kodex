package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.contract.http.BusinessInputRejectionReason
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
    stream(G.getEnvironmentsFlow) { _, _ -> admission.read { inventory.observe(identity.user) } }
    unary(G.revokeEnvironment) { _, b ->
        val requestedName = b.environmentName
        if (requestedName != null && '\u0000' in requestedName) {
            rejectBusinessInput(
                BusinessInputRejectionReason.InvalidArguments,
                field = "environmentName",
                phase = "resolve_environment",
            )
        }
        handleRevokeEnvironment(admission, inventory, b)
    }
    unary(G.renameEnvironment) { _, b ->
        handleRenameEnvironment(admission, inventory, b)
    }
    unary(G.listEnvironmentShells) { _, b ->
        handleListEnvironmentShells(
            admission = admission,
            inventory = inventory,
            shells = shells,
            database = bridge.currentDatabase(),
            explicitEnvironmentId = b.environmentId,
            environmentName = b.environmentName,
            callerHint = b.callerHint,
        )
    }
    unary(G.upsertEnvironmentShell) { _, b ->
        handleUpsertEnvironmentShell(
            admission = admission,
            inventory = inventory,
            shells = shells,
            environmentBridge = bridge,
            database = bridge.currentDatabase(),
            explicitEnvironmentId = b.environmentId,
            environmentName = b.environmentName,
            callerHint = b.callerHint,
            name = b.name,
            mode = b.mode,
            base = b.base,
            script = b.script,
            scriptFile = b.scriptFile,
            description = b.description,
            scope = b.scope,
        )
    }
    unary(G.deleteEnvironmentShell) { _, b ->
        handleDeleteEnvironmentShell(
            admission = admission,
            inventory = inventory,
            shells = shells,
            database = bridge.currentDatabase(),
            explicitEnvironmentId = b.environmentId,
            environmentName = b.environmentName,
            callerHint = b.callerHint,
            name = b.name,
            scope = b.scope,
        )
    }
    unary(G.refreshEnvironmentShells) { _, b ->
        handleRefreshEnvironmentShells(
            admission = admission,
            inventory = inventory,
            shells = shells,
            database = bridge.currentDatabase(),
            explicitEnvironmentId = b.environmentId,
            environmentName = b.environmentName,
            callerHint = b.callerHint,
            scope = b.scope,
        )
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
