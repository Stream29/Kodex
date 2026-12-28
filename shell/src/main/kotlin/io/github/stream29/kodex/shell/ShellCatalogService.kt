package io.github.stream29.kodex.shell

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.ShellsProbed
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell

private val logger = KotlinLogging.logger {}

public interface EnvironmentShellStore {
    public suspend fun read(environmentId: EnvironmentId): EnvironmentShellState

    /** Verify write ownership and decode current state in one short transaction without holding locks across I/O. */
    public suspend fun requireWritable(environmentId: EnvironmentId, expectedOwner: ResourceOwner)

    /** Run the transformation under the environment lock and persist its result atomically. */
    public suspend fun update(
        environmentId: EnvironmentId,
        expectedOwner: ResourceOwner,
        transform: (EnvironmentShellState) -> EnvironmentShellState,
    ): EnvironmentShellState
}

public fun interface ShellProbePort {
    public suspend fun probe(environmentId: EnvironmentId): ShellsProbed
}

public class ShellCatalogService(
    private val store: EnvironmentShellStore,
    public val resolver: EnvironmentShellResolver,
    private val probe: ShellProbePort,
) {
    public suspend fun list(envId: EnvironmentId): EnvironmentShellCatalog = ShellRules.buildCatalog(store.read(envId))

    public suspend fun availableNames(envId: EnvironmentId): List<String> =
        list(envId).shells.filter { it.available }.map { it.name }.distinct().sorted()

    public suspend fun refresh(envId: EnvironmentId, expectedOwner: ResourceOwner): EnvironmentShellCatalog {
        store.requireWritable(envId, expectedOwner) // Reject missing, transferred or undecodable environments before dispatch.
        val result = probe.probe(envId)
        val updated = store.update(envId, expectedOwner) {
            it.withDetectedShells(result.discoveredShells, result.hostDefaultShell)
        }
        return ShellRules.buildCatalog(updated)
    }

    public suspend fun upsert(
        environmentId: EnvironmentId,
        expectedOwner: ResourceOwner,
        name: String,
        mode: UpsertEnvironmentShellMode,
        base: String? = null,
        script: String? = null,
        description: String? = null,
    ): EnvironmentShellCatalog {
        val updated = store.update(environmentId, expectedOwner) { state ->
            val shell = ShellRules.validateUpsert(state, name, mode, base, script, description)
            state.copy(registered = state.registered.filterNot { it.name == shell.name } + shell)
        }
        return ShellRules.buildCatalog(updated)
    }

    public suspend fun removeDerived(
        expectedOwner: ResourceOwner,
        request: DeleteEnvironmentShellRequest,
    ): EnvironmentShellCatalog {
        val updated = store.update(request.environmentId, expectedOwner) { state ->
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
