package io.github.stream29.kodex.shell

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.ShellsProbed
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell

private val logger = KotlinLogging.logger {}

public interface EnvironmentShellStore {
    public suspend fun read(environmentId: EnvironmentId): EnvironmentShellState

    /** Run the transformation under the environment lock and persist its result atomically. */
    public suspend fun update(
        environmentId: EnvironmentId,
        transform: (EnvironmentShellState) -> EnvironmentShellState,
    ): EnvironmentShellState
}

public fun interface ShellProbePort {
    public suspend fun probe(environmentId: EnvironmentId): ShellsProbed
}

public class ShellCatalogService(
    private val store: EnvironmentShellStore,
    private val probe: ShellProbePort,
) {
    public val resolver: EnvironmentShellResolver = EnvironmentShellResolver(store)

    public suspend fun list(envId: EnvironmentId): EnvironmentShellCatalog = ShellRules.buildCatalog(store.read(envId))

    public suspend fun availableNames(envId: EnvironmentId): List<String> =
        list(envId).shells.filter { it.available }.map { it.name }.distinct().sorted()

    public suspend fun refresh(envId: EnvironmentId): EnvironmentShellCatalog {
        store.read(envId) // Reject revoked environments before dispatch.
        val result = probe.probe(envId)
        return syncAutoDetected(envId, result.discoveredShells, result.hostDefaultShell)
    }

    public suspend fun syncAutoDetected(
        envId: EnvironmentId,
        discovered: List<AutoDetectedShell>,
        hostDefault: String?,
    ): EnvironmentShellCatalog = ShellRules.buildCatalog(store.update(envId) { it.withDetectedShells(discovered, hostDefault) })

    public suspend fun addDerived(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog =
        upsert(request.copy(mode = UpsertEnvironmentShellMode.CreateOnly))

    public suspend fun updateDerived(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog =
        upsert(request.copy(mode = UpsertEnvironmentShellMode.UpdateOnly))

    private suspend fun upsert(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog {
        val updated = store.update(request.environmentId) { state ->
            val shell = ShellRules.validateUpsert(state, request)
            state.copy(registered = state.registered.filterNot { it.name == shell.name } + shell)
        }
        return ShellRules.buildCatalog(updated)
    }

    public suspend fun removeDerived(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog {
        val updated = store.update(request.environmentId) { state ->
            val name = ShellRules.validateDelete(state, request.name)
            state.copy(registered = state.registered.filterNot { it.name == name })
        }
        return ShellRules.buildCatalog(updated)
    }
}

/** The synchronous Hello transaction and asynchronous refresh apply the same merge rule. */
public fun EnvironmentShellState.withDetectedShells(
    discovered: List<AutoDetectedShell>,
    hostDefault: String?,
): EnvironmentShellState {
    val filtered = ShellRules.filterAutoDetectedConflicts(discovered, hostDefault, registered)
    if (filtered.skippedConflicts.isNotEmpty()) {
        logger.warn {
            "Skipped auto-detected shell(s) on environment '${environmentId.value}' because they conflict " +
                "with user-registered shell names: ${filtered.skippedConflicts.joinToString(", ")}"
        }
    }
    return copy(autoDetected = filtered.surviving, hostDefaultShell = filtered.resolvedHostDefault)
}
