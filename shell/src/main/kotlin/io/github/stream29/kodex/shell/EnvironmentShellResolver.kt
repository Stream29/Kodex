package io.github.stream29.kodex.shell

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSpec
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.utils.shellclient.LoweredShellLaunch
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import io.github.stream29.kodex.utils.shellclient.ShellName

public data class RegisteredEnvironmentShell(
    public val name: String,
    public val base: String,
    public val script: String,
    public val description: String = "",
)

public data class EnvironmentShellState(
    public val environmentId: EnvironmentId,
    public val osPlatform: OsPlatform,
    public val autoDetected: List<AutoDetectedShell> = emptyList(),
    public val hostDefaultShell: String? = null,
    public val registered: List<RegisteredEnvironmentShell> = emptyList(),
)

internal data class AutoDetectedShellSyncResult(
    val surviving: List<AutoDetectedShell>,
    val skippedConflicts: List<String>,
    val resolvedHostDefault: String?,
)

public class EnvironmentShellResolver(private val store: EnvironmentShellStore) {
    public suspend fun lowerLaunch(
        envId: EnvironmentId,
        requestedShell: String?,
        rawCommand: String,
    ): LoweredShellLaunch = ShellRules.resolveLaunch(store.read(envId), requestedShell, rawCommand)
}

internal object ShellRules {
    private fun defaultName(shells: List<AutoDetectedShell>, hostDefault: String?): String? =
        hostDefault?.takeIf { name -> shells.any { it.name == name } } ?: shells.firstOrNull()?.name

    internal fun filterAutoDetectedConflicts(
        discovered: List<AutoDetectedShell>,
        hostDefaultShell: String?,
        registered: List<RegisteredEnvironmentShell>,
    ): AutoDetectedShellSyncResult {
        val registeredNames = registered.mapTo(hashSetOf()) { it.name }
        val (skipped, surviving) = discovered.distinctBy { it.name }.partition { it.name in registeredNames }
        return AutoDetectedShellSyncResult(
            surviving, skipped.map { it.name }, defaultName(surviving, hostDefaultShell),
        )
    }

    private fun validateShellName(raw: String): String = try {
        ShellName(raw).value
    } catch (failure: IllegalArgumentException) {
        throw ShellRejected(ShellRejectionReason.InvalidRequest, "Invalid shell name '$raw': must match [A-Za-z0-9][A-Za-z0-9._-]{0,63}.", failure)
    }

    public fun validateUpsert(
        state: EnvironmentShellState,
        name: String,
        mode: UpsertEnvironmentShellMode,
        base: String? = null,
        script: String? = null,
        description: String? = null,
    ): RegisteredEnvironmentShell {
        val resolvedName = validateShellName(name)
        if (state.autoDetected.any { it.name == resolvedName }) {
            throw ShellRejected(ShellRejectionReason.InvalidRequest, "Shell name '$resolvedName' is already used by an auto-detected shell.")
        }
        val existing = state.registered.firstOrNull { it.name == resolvedName }
        val (resolvedBase, resolvedScript, resolvedDescription) = when (mode) {
            UpsertEnvironmentShellMode.CreateOnly -> {
                if (existing != null) {
                    throw ShellRejected(ShellRejectionReason.InvalidRequest, "Shell '$resolvedName' already exists. Use shell update instead.")
                }
                Triple(
                    base ?: throw ShellRejected(ShellRejectionReason.InvalidRequest, "Base must be an available built-in interpreter. Run kodex script list."),
                    script ?: throw ShellRejected(ShellRejectionReason.InvalidRequest, "Derived shell script must not be blank or contain NUL bytes."),
                    description.orEmpty(),
                )
            }
            UpsertEnvironmentShellMode.UpdateOnly -> {
                if (existing == null) {
                    throw ShellRejected(ShellRejectionReason.NotRegistered, "Registered shell '$resolvedName' was not found.")
                }
                Triple(
                    base ?: existing.base,
                    script ?: existing.script,
                    description ?: existing.description,
                )
            }
        }
        if (state.autoDetected.none { it.name == resolvedBase }) {
            throw ShellRejected(ShellRejectionReason.InvalidRequest, "Base '$resolvedBase' must be an available built-in interpreter. Run kodex script list.")
        }
        if (resolvedScript.isBlank() || '\u0000' in resolvedScript) {
            throw ShellRejected(ShellRejectionReason.InvalidRequest, "Derived shell script must not be blank or contain NUL bytes.")
        }
        if ('\u0000' in resolvedDescription) {
            throw ShellRejected(ShellRejectionReason.InvalidRequest, "Shell description must not contain NUL bytes.")
        }
        return RegisteredEnvironmentShell(resolvedName, resolvedBase, resolvedScript, resolvedDescription)
    }

    public fun validateDelete(state: EnvironmentShellState, rawName: String): String {
        val name = validateShellName(rawName)
        if (state.autoDetected.any { it.name == name }) {
            throw ShellRejected(ShellRejectionReason.InvalidRequest, "Auto-detected shell '$name' cannot be removed.")
        }
        if (state.registered.none { it.name == name }) {
            throw ShellRejected(ShellRejectionReason.NotRegistered, "Registered shell '$name' was not found.")
        }
        return name
    }

    private fun unavailableBase(base: String): String =
        "Base built-in interpreter '$base' is currently unavailable; run kodex script refresh once installed."

    public fun buildCatalog(state: EnvironmentShellState): EnvironmentShellCatalog {
        val default = defaultName(state.autoDetected, state.hostDefaultShell)
        val directNames = state.autoDetected.mapTo(hashSetOf()) { it.name }
        val direct = state.autoDetected.map {
            EnvironmentShellDescriptor(
                name = it.name,
                spec = EnvironmentShellSpec.Direct(it.kind, it.executable, it.args, it.version),
                isDefault = it.name == default,
            )
        }
        val derived = state.registered.sortedBy { it.name }.map {
            val available = it.base in directNames
            EnvironmentShellDescriptor(
                name = it.name,
                spec = EnvironmentShellSpec.Derived(it.base, it.script),
                description = it.description,
                available = available,
                unavailableReason = if (available) null else unavailableBase(it.base),
            )
        }
        return EnvironmentShellCatalog(state.environmentId, state.osPlatform, default, direct + derived)
    }

    public fun resolveLaunch(
        state: EnvironmentShellState,
        requestedShell: String?,
        rawCommand: String,
    ): LoweredShellLaunch {
        val name = requestedShell?.trim() ?: defaultName(state.autoDetected, state.hostDefaultShell)
            ?: throw ShellRejected(ShellRejectionReason.NotRegistered, "No direct shell is available on '${state.environmentId.value}'.")
        if (name.isEmpty()) throw ShellRejected(ShellRejectionReason.InvalidRequest, "Shell name must not be blank.")
        state.autoDetected.firstOrNull { it.name == name }?.let {
            return LoweredShellLaunch(it.name, it.directSpec(), rawCommand)
        }
        val derived = state.registered.firstOrNull { it.name == name } ?: run {
            val available = buildCatalog(state).shells.filter { it.available }.joinToString { it.name }
            throw ShellRejected(
                ShellRejectionReason.NotRegistered,
                "Unknown shell '$name' on '${state.environmentId.value}'. Available shells: ${available.ifEmpty { "(none)" }}.",
            )
        }
        val base = state.autoDetected.firstOrNull { it.name == derived.base }
            ?: throw ShellRejected(ShellRejectionReason.NotRegistered, unavailableBase(derived.base))
        if ('\u0000' in rawCommand) {
            throw ShellRejected(ShellRejectionReason.InvalidRequest, "KODEX_CMD for derived shell '$name' cannot contain NUL bytes.")
        }
        val limit = if (state.osPlatform == OsPlatform.Windows) 30_000 else 120_000
        val bytes = rawCommand.encodeToByteArray().size
        if (bytes > limit) {
            throw ShellRejected(
                ShellRejectionReason.InvalidRequest,
                "KODEX_CMD for derived shell '$name' is $bytes UTF-8 bytes; the limit on ${state.osPlatform} is $limit bytes.",
            )
        }
        return LoweredShellLaunch(name, base.directSpec(), derived.script, mapOf("KODEX_CMD" to rawCommand))
    }

    private fun AutoDetectedShell.directSpec(): ResolvedShellSpec = try {
        ResolvedShellSpec(name, kind, executable, args)
    } catch (failure: IllegalArgumentException) {
        throw ShellRejected(ShellRejectionReason.InvalidRequest, failure.message ?: "Invalid direct shell '$name'.", failure)
    }
}
