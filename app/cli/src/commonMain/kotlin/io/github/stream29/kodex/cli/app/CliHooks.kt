package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

@Serializable
private data class CliHookRow(
    val scope: String,
    val name: String,
    @SerialName("env_name")
    val envName: String?,
    @SerialName("env_status")
    val envStatus: String,
    val types: List<NotificationHookType>,
    val command: String,
)

@Serializable
private data class CliHookMutationResult(
    val scope: String,
    val name: String,
    @SerialName("env_name")
    val envName: String? = null,
    val removed: Boolean? = null,
)

internal suspend fun listCliHooks(
    command: HookListCommand,
    rpc: GlobalBusiness,
    writeStdout: (String) -> Unit,
): Int {
    val environmentsById = rpc.getEnvironments().associateBy { it.environmentId.value }
    val rows = buildList {
        if (command.scope == CliHookListScope.All || command.scope == CliHookListScope.Backend) {
            for (hook in rpc.getSettings().hooks) {
                add(hook.toCliRow("backend", environmentsById))
            }
        }
        if (command.scope == CliHookListScope.All || command.scope == CliHookListScope.Frontend) {
            for (hook in rpc.getFrontendSettings().hooks) {
                add(hook.toCliRow("frontend", environmentsById))
            }
        }
    }
    writeStdout(CliToolJson.encodeToString(ListSerializer(CliHookRow.serializer()), rows))
    return 0
}

internal suspend fun addCliHook(
    command: HookAddCommand,
    rpc: GlobalBusiness,
    writeStdout: (String) -> Unit,
    writeStderr: (String) -> Unit,
): Int {
    val trimmedName = command.hookName.trim()
    if (trimmedName.isEmpty()) {
        writeStderr("Hook name must not be blank.")
        return 1
    }
    if (command.command.isBlank()) {
        writeStderr("Hook command must not be blank.")
        return 1
    }
    val supportedTypes = when (command.scope) {
        CliHookTargetScope.Backend -> NotificationHookType.entries.toSet()
        CliHookTargetScope.Frontend -> setOf(NotificationHookType.StopUnhandledError)
    }
    val selectedTypes = if (command.types.isEmpty()) supportedTypes else command.types.toSet()
    if (!selectedTypes.all { it in supportedTypes }) {
        writeStderr("Frontend hooks only support 'stop_unhandled_error'.")
        return 1
    }

    val target = try {
        resolveMutableEnvironmentByName(rpc.getEnvironments(), command.envName)
    } catch (rejected: OperationRejected) {
        writeStderr(rejected.diagnostic)
        return 1
    }

    val hook = NotificationHook(
        name = trimmedName,
        types = selectedTypes,
        command = command.command,
        environmentId = target.environmentId.value,
    )

    val applied = when (command.scope) {
        CliHookTargetScope.Backend -> {
            val current = rpc.getSettings()
            if (current.hooks.any { it.name == trimmedName }) {
                writeStderr("A backend hook named '$trimmedName' already exists.")
                return 1
            }
            rpc.compareAndSetSettings(current, current.copy(hooks = current.hooks + hook))
        }
        CliHookTargetScope.Frontend -> {
            val current = rpc.getFrontendSettings()
            if (current.hooks.any { it.name == trimmedName }) {
                writeStderr("A frontend hook named '$trimmedName' already exists.")
                return 1
            }
            rpc.compareAndSetFrontendSettings(current, current.copy(hooks = current.hooks + hook))
        }
    }
    if (!applied) {
        writeStderr("Settings conflict: settings changed during this command; retry 'kodex hook add'.")
        return 1
    }
    writeStdout(
        CliToolJson.encodeToString(
            CliHookMutationResult.serializer(),
            CliHookMutationResult(
                scope = command.scope.wireName(),
                name = trimmedName,
                envName = target.displayName,
            ),
        ),
    )
    return 0
}

internal suspend fun removeCliHook(
    command: HookRemoveCommand,
    rpc: GlobalBusiness,
    writeStdout: (String) -> Unit,
    writeStderr: (String) -> Unit,
): Int {
    val trimmedName = command.hookName.trim()
    val applied = when (command.scope) {
        CliHookTargetScope.Backend -> {
            val current = rpc.getSettings()
            val updated = current.hooks.filterNot { it.name == trimmedName }
            if (updated.size == current.hooks.size) {
                writeStderr("No backend hook named '$trimmedName' was found.")
                return 1
            }
            rpc.compareAndSetSettings(current, current.copy(hooks = updated))
        }
        CliHookTargetScope.Frontend -> {
            val current = rpc.getFrontendSettings()
            val updated = current.hooks.filterNot { it.name == trimmedName }
            if (updated.size == current.hooks.size) {
                writeStderr("No frontend hook named '$trimmedName' was found.")
                return 1
            }
            rpc.compareAndSetFrontendSettings(current, current.copy(hooks = updated))
        }
    }
    if (!applied) {
        writeStderr("Settings conflict: settings changed during this command; retry 'kodex hook remove'.")
        return 1
    }
    writeStdout(
        CliToolJson.encodeToString(
            CliHookMutationResult.serializer(),
            CliHookMutationResult(
                scope = command.scope.wireName(),
                name = trimmedName,
                removed = true,
            ),
        ),
    )
    return 0
}

private fun NotificationHook.toCliRow(
    scope: String,
    environmentsById: Map<String, EnvironmentDescriptor>,
): CliHookRow {
    val env = environmentsById[environmentId]
    val status = when (env?.status) {
        EnvironmentStatus.Online -> "online"
        EnvironmentStatus.Offline -> "offline"
        EnvironmentStatus.Revoked -> "revoked"
        null -> "unknown"
    }
    return CliHookRow(
        scope = scope,
        name = name,
        envName = env?.displayName,
        envStatus = status,
        types = types.sortedBy { it.ordinal },
        command = command,
    )
}

private fun CliHookTargetScope.wireName(): String = when (this) {
    CliHookTargetScope.Backend -> "backend"
    CliHookTargetScope.Frontend -> "frontend"
}
