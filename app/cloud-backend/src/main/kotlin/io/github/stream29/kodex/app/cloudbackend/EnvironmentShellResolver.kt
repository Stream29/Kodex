package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSource
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.utils.shellclient.ResolvedShellHop
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.ShellLaunchSpec
import io.github.stream29.kodex.utils.shellclient.ShellName

internal const val MaxDerivedShellHops: Int = 16

/** Persisted user-registered shell row for one environment. */
public data class RegisteredEnvironmentShell(
    public val name: String,
    public val kind: ShellKind,
    public val spec: ShellLaunchSpec,
    public val description: String = "",
)

/** Complete in-memory snapshot of one environment's auto-detected and registered shell catalog. */
public data class EnvironmentShellState(
    public val environmentId: EnvironmentId,
    public val osPlatform: OsPlatform,
    public val autoDetected: List<AutoDetectedShell> = emptyList(),
    public val hostDefaultShell: String? = null,
    public val defaultShellOverride: String? = null,
    public val registered: List<RegisteredEnvironmentShell> = emptyList(),
)

/** Result of filtering newly discovered host shells against existing user-registered entries. */
internal data class AutoDetectedShellSyncResult(
    val surviving: List<AutoDetectedShell>,
    val skippedConflicts: List<String>,
    val resolvedHostDefault: String?,
)

/**
 * Pure per-environment shell catalog validator, catalog projector, and strict DAG resolver.
 *
 * Enforces:
 * - Disjoint namespace `C(e) = A(e) U R(e)` (registered entries cannot shadow auto-detected names).
 * - Finite acyclic derived chain with depth <= 16 ending at a `Direct` or auto-detected sink.
 * - Python closure (`base.kind == Python` implies derived `kind == Python`).
 * - Reserved environment key guard (`KODEX_*` / `_KODEX_*`, case-insensitive) on `Direct.env`.
 * - Strict default shell resolution: explicit `defaultShellOverride` never silently falls back.
 */
public object EnvironmentShellResolver {
    public fun parseKindWireName(raw: String): ShellKind = when (raw.trim().lowercase()) {
        "sh" -> ShellKind.Sh
        "bash" -> ShellKind.Bash
        "zsh" -> ShellKind.Zsh
        "fish" -> ShellKind.Fish
        "nu", "nushell" -> ShellKind.Nushell
        "powershell", "pwsh" -> ShellKind.PowerShell
        "cmd" -> ShellKind.Cmd
        "python", "python3" -> ShellKind.Python
        else -> rejectBusiness(
            BusinessErrorCode.INVALID_REQUEST,
            "Unknown shell kind '$raw'. Expected one of: sh, bash, zsh, fish, nu, powershell, cmd, python.",
        )
    }

    public fun kindWireName(kind: ShellKind): String = when (kind) {
        ShellKind.Sh -> "sh"
        ShellKind.Bash -> "bash"
        ShellKind.Zsh -> "zsh"
        ShellKind.Fish -> "fish"
        ShellKind.Nushell -> "nu"
        ShellKind.PowerShell -> "powershell"
        ShellKind.Cmd -> "cmd"
        ShellKind.Python -> "python"
    }

    public fun validateShellName(raw: String): ShellName = try {
        ShellName(raw)
    } catch (failure: IllegalArgumentException) {
        rejectBusiness(
            BusinessErrorCode.INVALID_REQUEST,
            "Invalid shell name '$raw': must match [A-Za-z0-9][A-Za-z0-9._-]{0,63}.",
            cause = failure,
        )
    }

    public fun validateLaunchSpec(spec: ShellLaunchSpec) {
        when (spec) {
            is ShellLaunchSpec.Direct -> {
                if (spec.executable.isBlank() || '\u0000' in spec.executable) {
                    rejectBusiness(
                        BusinessErrorCode.INVALID_REQUEST,
                        "Direct shell executable must not be blank or contain NUL bytes.",
                    )
                }
                if (spec.args.any { '\u0000' in it }) {
                    rejectBusiness(
                        BusinessErrorCode.INVALID_REQUEST,
                        "Direct shell arguments must not contain NUL bytes.",
                    )
                }
                for ((key, value) in spec.env) {
                    if (key.isBlank() || '=' in key || '\u0000' in key) {
                        rejectBusiness(
                            BusinessErrorCode.INVALID_REQUEST,
                            "Invalid environment variable name '$key' in direct shell definition.",
                        )
                    }
                    if (isReservedKodexEnvKey(key)) {
                        rejectBusiness(
                            BusinessErrorCode.INVALID_REQUEST,
                            "Shell definitions cannot override reserved environment variable '$key' (KODEX_* / _KODEX_*).",
                        )
                    }
                    if ('\u0000' in value) {
                        rejectBusiness(
                            BusinessErrorCode.INVALID_REQUEST,
                            "Environment variable '$key' value must not contain NUL bytes.",
                        )
                    }
                }
            }
            is ShellLaunchSpec.Derived -> {
                validateShellName(spec.base)
                if (spec.script.isBlank() || '\u0000' in spec.script) {
                    rejectBusiness(
                        BusinessErrorCode.INVALID_REQUEST,
                        "Derived shell script must not be blank or contain NUL bytes.",
                    )
                }
            }
        }
    }

    internal fun filterAutoDetectedConflicts(
        discovered: List<AutoDetectedShell>,
        hostDefaultShell: String?,
        registered: List<RegisteredEnvironmentShell>,
    ): AutoDetectedShellSyncResult {
        val registeredNames = registered.mapTo(linkedSetOf()) { it.name }
        val seen = linkedSetOf<String>()
        val surviving = mutableListOf<AutoDetectedShell>()
        val skippedConflicts = mutableListOf<String>()
        for (shell in discovered) {
            if (!seen.add(shell.name)) continue
            if (shell.name in registeredNames) {
                skippedConflicts += shell.name
                continue
            }
            surviving += shell
        }
        val survivingNames = surviving.mapTo(hashSetOf()) { it.name }
        val resolvedHostDefault = when {
            hostDefaultShell != null && hostDefaultShell in survivingNames -> hostDefaultShell
            else -> surviving.firstOrNull()?.name
        }
        return AutoDetectedShellSyncResult(
            surviving = surviving,
            skippedConflicts = skippedConflicts,
            resolvedHostDefault = resolvedHostDefault,
        )
    }

    public fun validateUpsert(
        state: EnvironmentShellState,
        request: UpsertEnvironmentShellRequest,
    ): RegisteredEnvironmentShell {
        val name = validateShellName(request.name).value
        validateLaunchSpec(request.spec)
        if ('\u0000' in request.description) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Shell description must not contain NUL bytes.")
        }

        if (state.autoDetected.any { it.name == name }) {
            rejectBusiness(
                BusinessErrorCode.INVALID_REQUEST,
                "Shell name '$name' is already used by an auto-detected built-in shell on environment '${state.environmentId.value}'. Choose a different name.",
            )
        }
        val existing = state.registered.firstOrNull { it.name == name }
        when (request.mode) {
            UpsertEnvironmentShellMode.CreateOnly -> {
                if (existing != null) {
                    rejectBusiness(
                        BusinessErrorCode.INVALID_REQUEST,
                        "Shell '$name' already exists on environment '${state.environmentId.value}'. Use update instead.",
                    )
                }
            }
            UpsertEnvironmentShellMode.UpdateOnly -> {
                if (existing == null) {
                    rejectBusiness(
                        BusinessErrorCode.SHELL_NOT_REGISTERED,
                        "Registered shell '$name' was not found on environment '${state.environmentId.value}'.",
                    )
                }
            }
        }

        val candidate = RegisteredEnvironmentShell(
            name = name,
            kind = request.kind,
            spec = request.spec,
            description = request.description,
        )
        val candidateRegistered = state.registered.filterNot { it.name == name } + candidate
        val candidateState = state.copy(registered = candidateRegistered)

        // Validate the new/updated entry itself.
        expandShellOrReject(candidateState, name)

        // On update, ensure existing dependents still form valid, acyclic, Python-closed chains <= 16 hops.
        if (existing != null) {
            val dependentNames = collectTransitiveDependents(candidateRegistered, name)
            for (dependent in dependentNames) {
                expandShellOrReject(candidateState, dependent)
            }
        }
        return candidate
    }

    public fun validateDelete(
        state: EnvironmentShellState,
        rawName: String,
    ): String {
        val name = validateShellName(rawName).value
        if (state.autoDetected.any { it.name == name }) {
            rejectBusiness(
                BusinessErrorCode.INVALID_REQUEST,
                "Auto-detected shell '$name' cannot be removed.",
            )
        }
        if (state.registered.none { it.name == name }) {
            val registeredNames = state.registered.map { it.name }.sorted()
            val suffix = if (registeredNames.isEmpty()) "(none)" else registeredNames.joinToString(", ")
            rejectBusiness(
                BusinessErrorCode.SHELL_NOT_REGISTERED,
                "Registered shell '$name' was not found on environment '${state.environmentId.value}'. Registered shells: $suffix.",
            )
        }
        val dependents = state.registered
            .filter { (it.spec as? ShellLaunchSpec.Derived)?.base == name }
            .map { it.name }
            .sorted()
        if (dependents.isNotEmpty()) {
            rejectBusiness(
                BusinessErrorCode.INVALID_REQUEST,
                "Cannot remove shell '$name' because derived shell(s) depend on it: ${dependents.joinToString(", ")}.",
            )
        }
        return name
    }

    public fun validateSetDefault(
        state: EnvironmentShellState,
        rawName: String?,
    ): String? {
        if (rawName == null) return null
        val name = validateShellName(rawName).value
        val existsInCatalog = state.autoDetected.any { it.name == name } || state.registered.any { it.name == name }
        if (!existsInCatalog) {
            val available = availableShellNames(state)
            rejectBusiness(
                BusinessErrorCode.SHELL_NOT_REGISTERED,
                "Unknown shell '$name' on environment '${state.environmentId.value}'. Available shells: ${formatShellList(available)}.",
            )
        }
        expandShellOrReject(state, name)
        return name
    }

    public fun buildCatalog(state: EnvironmentShellState): EnvironmentShellCatalog {
        val availabilityByName = linkedMapOf<String, Pair<Boolean, String?>>()
        for (auto in state.autoDetected) {
            availabilityByName[auto.name] = true to null
        }
        for (reg in state.registered) {
            val check = tryExpandShell(state, reg.name)
            availabilityByName[reg.name] = if (check.isSuccess) {
                true to null
            } else {
                false to (check.exceptionOrNull()?.message ?: "Shell definition cannot be resolved.")
            }
        }

        val effectiveDefault = when {
            state.defaultShellOverride != null -> state.defaultShellOverride
            state.hostDefaultShell != null && availabilityByName[state.hostDefaultShell]?.first == true ->
                state.hostDefaultShell
            else -> state.autoDetected.firstOrNull { availabilityByName[it.name]?.first == true }?.name
        }

        val autoDescriptors = state.autoDetected.map { auto ->
            EnvironmentShellDescriptor(
                name = auto.name,
                kind = auto.kind,
                source = EnvironmentShellSource.AutoDetected,
                spec = ShellLaunchSpec.Direct(executable = auto.executable, args = auto.args),
                version = auto.version,
                description = "",
                isDefault = auto.name == effectiveDefault,
                available = true,
                unavailableReason = null,
            )
        }
        val registeredDescriptors = state.registered
            .sortedBy { it.name }
            .map { reg ->
                val (available, reason) = availabilityByName[reg.name] ?: (false to "Shell definition cannot be resolved.")
                EnvironmentShellDescriptor(
                    name = reg.name,
                    kind = reg.kind,
                    source = EnvironmentShellSource.Registered,
                    spec = reg.spec,
                    version = null,
                    description = reg.description,
                    isDefault = reg.name == effectiveDefault,
                    available = available,
                    unavailableReason = reason,
                )
            }

        return EnvironmentShellCatalog(
            environmentId = state.environmentId,
            osPlatform = state.osPlatform,
            defaultShell = effectiveDefault,
            hostDefaultShell = state.hostDefaultShell,
            defaultShellOverride = state.defaultShellOverride,
            shells = autoDescriptors + registeredDescriptors,
        )
    }

    /**
     * Strictly resolves [requestedShell] (or the environment's effective default when null) to an
     * executable [ResolvedShellSpec]. Never falls back to an unregistered path or switches syntax
     * silently when an explicit `defaultShellOverride` is broken.
     */
    public fun resolve(
        state: EnvironmentShellState,
        requestedShell: String? = null,
    ): ResolvedShellSpec {
        val availableNames = availableShellNames(state)
        if (requestedShell != null) {
            val trimmed = requestedShell.trim()
            if (trimmed.isEmpty()) {
                rejectBusiness(
                    BusinessErrorCode.INVALID_REQUEST,
                    "Shell name must not be blank. Available shells: ${formatShellList(availableNames)}.",
                )
            }
            val exists = state.autoDetected.any { it.name == trimmed } || state.registered.any { it.name == trimmed }
            if (!exists) {
                rejectBusiness(
                    BusinessErrorCode.SHELL_NOT_REGISTERED,
                    "Unknown shell '$trimmed' on environment '${state.environmentId.value}'. Available shells: ${formatShellList(availableNames)}.",
                )
            }
            return expandShellOrReject(state, trimmed)
        }

        val overrideName = state.defaultShellOverride
        if (overrideName != null) {
            val exists = state.autoDetected.any { it.name == overrideName } || state.registered.any { it.name == overrideName }
            if (!exists) {
                rejectBusiness(
                    BusinessErrorCode.SHELL_NOT_REGISTERED,
                    "Configured default shell override '$overrideName' on environment '${state.environmentId.value}' is no longer present. Available shells: ${formatShellList(availableNames)}.",
                )
            }
            return try {
                expandShellOrReject(state, overrideName)
            } catch (failure: BusinessRejected) {
                rejectBusiness(
                    failure.code,
                    "Configured default shell override '$overrideName' on environment '${state.environmentId.value}' is unavailable: ${failure.message}",
                    cause = failure,
                )
            }
        }

        val hostDefault = state.hostDefaultShell
        if (hostDefault != null && state.autoDetected.any { it.name == hostDefault }) {
            return expandShellOrReject(state, hostDefault)
        }
        val firstAuto = state.autoDetected.firstOrNull()
            ?: rejectBusiness(
                BusinessErrorCode.SHELL_NOT_REGISTERED,
                "No auto-detected or default shell is available on environment '${state.environmentId.value}'. Available shells: ${formatShellList(availableNames)}.",
            )
        return expandShellOrReject(state, firstAuto.name)
    }

    private fun availableShellNames(state: EnvironmentShellState): List<String> = buildList {
        for (auto in state.autoDetected) add(auto.name)
        for (reg in state.registered.sortedBy { it.name }) {
            if (tryExpandShell(state, reg.name).isSuccess) add(reg.name)
        }
    }

    private fun tryExpandShell(state: EnvironmentShellState, name: String): Result<ResolvedShellSpec> =
        runCatching { expandShellOrReject(state, name) }

    private fun expandShellOrReject(state: EnvironmentShellState, targetName: String): ResolvedShellSpec {
        val autoByName = state.autoDetected.associateBy { it.name }
        val regByName = state.registered.associateBy { it.name }

        // Entry lookup helper returning (name, kind, directSpec or derivedSpec).
        fun lookup(name: String): Pair<ShellKind, ShellLaunchSpec>? {
            autoByName[name]?.let { auto ->
                return auto.kind to ShellLaunchSpec.Direct(executable = auto.executable, args = auto.args)
            }
            regByName[name]?.let { reg ->
                return reg.kind to reg.spec
            }
            return null
        }

        val target = lookup(targetName)
            ?: rejectBusiness(
                BusinessErrorCode.SHELL_NOT_REGISTERED,
                "Shell '$targetName' does not exist on environment '${state.environmentId.value}'.",
            )

        val visited = linkedSetOf<String>()
        val reverseHops = mutableListOf<ResolvedShellHop>()
        var currentName = targetName
        var currentKind = target.first
        var currentSpec = target.second

        while (true) {
            if (!visited.add(currentName)) {
                val cycle = (visited.toList() + currentName).joinToString(" -> ")
                rejectBusiness(
                    BusinessErrorCode.INVALID_REQUEST,
                    "Derived shell cycle detected on environment '${state.environmentId.value}': $cycle.",
                )
            }
            validateLaunchSpec(currentSpec)
            when (val spec = currentSpec) {
                is ShellLaunchSpec.Direct -> {
                    val hops = reverseHops.asReversed()
                    if (hops.size > MaxDerivedShellHops) {
                        rejectBusiness(
                            BusinessErrorCode.INVALID_REQUEST,
                            "Shell '$targetName' exceeds maximum derived depth of $MaxDerivedShellHops hops (found ${hops.size}).",
                        )
                    }
                    var previousKind = currentKind
                    for (hop in hops) {
                        if (previousKind == ShellKind.Python && hop.targetKind != ShellKind.Python) {
                            rejectBusiness(
                                BusinessErrorCode.INVALID_REQUEST,
                                "Shell '$targetName' cannot derive kind '${kindWireName(hop.targetKind)}' from a Python base shell; Python streams can only derive Python streams.",
                            )
                        }
                        previousKind = hop.targetKind
                    }
                    return try {
                        ResolvedShellSpec(
                            name = targetName,
                            kind = target.first,
                            baseKind = currentKind,
                            baseExecutable = spec.executable,
                            baseArgs = spec.args,
                            hops = hops,
                            baseEnv = spec.env,
                            baseLogin = spec.login,
                        )
                    } catch (failure: IllegalArgumentException) {
                        rejectBusiness(
                            BusinessErrorCode.INVALID_REQUEST,
                            failure.message ?: "Invalid resolved shell '$targetName'.",
                            cause = failure,
                        )
                    }
                }
                is ShellLaunchSpec.Derived -> {
                    reverseHops += ResolvedShellHop(targetKind = currentKind, script = spec.script)
                    if (reverseHops.size > MaxDerivedShellHops) {
                        rejectBusiness(
                            BusinessErrorCode.INVALID_REQUEST,
                            "Shell '$targetName' exceeds maximum derived depth of $MaxDerivedShellHops hops.",
                        )
                    }
                    val base = lookup(spec.base)
                        ?: rejectBusiness(
                            BusinessErrorCode.INVALID_REQUEST,
                            "Derived shell '$currentName' references missing base shell '${spec.base}' on environment '${state.environmentId.value}'.",
                        )
                    if (base.first == ShellKind.Python && currentKind != ShellKind.Python) {
                        rejectBusiness(
                            BusinessErrorCode.INVALID_REQUEST,
                            "Derived shell '$currentName' has kind '${kindWireName(currentKind)}' but its base '${spec.base}' is Python; Python streams can only derive Python streams.",
                        )
                    }
                    currentName = spec.base
                    currentKind = base.first
                    currentSpec = base.second
                }
            }
        }
    }

    private fun collectTransitiveDependents(
        registered: List<RegisteredEnvironmentShell>,
        rootName: String,
    ): List<String> {
        val childrenByBase = mutableMapOf<String, MutableList<String>>()
        for (shell in registered) {
            val base = (shell.spec as? ShellLaunchSpec.Derived)?.base ?: continue
            childrenByBase.getOrPut(base) { mutableListOf() } += shell.name
        }
        val visited = linkedSetOf<String>()
        val queue = ArrayDeque<String>()
        queue += rootName
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            for (child in childrenByBase[next].orEmpty()) {
                if (visited.add(child)) {
                    queue += child
                }
            }
        }
        return visited.toList()
    }

    private fun isReservedKodexEnvKey(key: String): Boolean =
        key.startsWith("KODEX_", ignoreCase = true) || key.startsWith("_KODEX_", ignoreCase = true)

    private fun formatShellList(names: List<String>): String =
        if (names.isEmpty()) "(none)" else names.joinToString(", ")
}
