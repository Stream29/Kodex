package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.EnvironmentShellResolver
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.rpc.server.GlobalOperationRejected
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.ShellLaunchSpec
import io.github.stream29.kodex.utils.shellclient.ShellName
import io.ktor.http.HttpStatusCode

private val ShellEnvOption = CliOption(
    name = "--env",
    value = "ENV",
    description = "Target environment name or ID (defaults to current Agent environment or sole online environment).",
    aliases = listOf("-e"),
)

private val ShellUpsertOptions = listOf(
    ShellEnvOption,
    CliOption("--kind", "KIND", "Shell kind: sh, bash, zsh, fish, nu, powershell, cmd, python (optional for derived; defaults to base kind)."),
    CliOption("--description", "TEXT", "Optional human-readable description."),
    CliOption("--executable", "PATH", "Direct shell executable path."),
    CliOption("--arg", "ARG", "Direct shell executable argument (repeatable).", repeatable = true),
    CliOption("--env-var", "KEY=VALUE", "Direct shell environment variable override (repeatable; KODEX_* forbidden).", repeatable = true),
    CliOption("--login", description = "Force login initialization for a direct shell."),
    CliOption("--no-login", description = "Disable login initialization for a direct shell."),
    CliOption("--base", "SHELL", "Base shell name for a derived shell."),
    CliOption("--script", "SCRIPT", "Inline handoff/init script for a derived shell."),
    CliOption("--script-stdin", description = "Read derived shell handoff/init script from standard input."),
)

internal fun CliCommandRegistry.registerShellCommands(backend: CliCoreBackend) {
    group("shell", summary = "Inspect, refresh, and configure per-environment shells.")

    command(
        "shell", "list",
        summary = "List auto-detected and registered shells for an execution environment.",
        options = listOf(ShellEnvOption),
    ) { args ->
        args.operands(0)
        runShellCommand("list_shells") {
            val envId = resolveTargetEnvironmentId(backend, args.option("--env"))
            val catalog = backend.listEnvironmentShells(envId)
            cliJson(EnvironmentShellCatalog.serializer(), catalog)
        }
    }

    command(
        "shell", "refresh",
        summary = "Re-probe built-in shells on a live execution environment and update its catalog.",
        options = listOf(ShellEnvOption),
    ) { args ->
        args.operands(0)
        runShellCommand("refresh_shells") {
            val envId = resolveTargetEnvironmentId(backend, args.option("--env"))
            val catalog = backend.refreshEnvironmentShells(envId)
            cliJson(EnvironmentShellCatalog.serializer(), catalog)
        }
    }

    command(
        "shell", "add",
        summary = "Register a new direct or derived shell on an execution environment.",
        usage = "<name>",
        options = ShellUpsertOptions,
    ) { args ->
        handleShellUpsert(backend, args, UpsertEnvironmentShellMode.CreateOnly, "add_shell")
    }

    command(
        "shell", "update",
        summary = "Update an existing registered direct or derived shell on an execution environment.",
        usage = "<name>",
        options = ShellUpsertOptions,
    ) { args ->
        handleShellUpsert(backend, args, UpsertEnvironmentShellMode.UpdateOnly, "update_shell")
    }

    command(
        "shell", "remove",
        summary = "Remove a registered shell from an execution environment.",
        usage = "<name>",
        options = listOf(ShellEnvOption),
    ) { args ->
        args.operands(1)
        val name = parseShellNameArg(args.operand(0, "name"))
        runShellCommand("remove_shell") {
            val envId = resolveTargetEnvironmentId(backend, args.option("--env"))
            val catalog = backend.deleteEnvironmentShell(DeleteEnvironmentShellRequest(envId, name))
            cliJson(EnvironmentShellCatalog.serializer(), catalog)
        }
    }

    command(
        "shell", "set-default",
        summary = "Set or reset an execution environment's default shell override.",
        usage = "[<name> | --host-default]",
        options = listOf(
            ShellEnvOption,
            CliOption("--host-default", description = "Clear the override and restore the host auto-detected default shell."),
        ),
    ) { args ->
        val hostDefault = args.flag("--host-default")
        val targetName = when {
            hostDefault && args.positionals.isNotEmpty() ->
                cliUsage("Specify either a shell <name> or --host-default, not both.")
            hostDefault -> null
            args.positionals.size == 1 -> parseShellNameArg(args.operand(0, "name"))
            else -> cliUsage("Specify a shell <name> or --host-default.")
        }
        runShellCommand("set_default_shell") {
            val envId = resolveTargetEnvironmentId(backend, args.option("--env"))
            val catalog = backend.setEnvironmentDefaultShell(SetEnvironmentDefaultShellRequest(envId, targetName))
            cliJson(EnvironmentShellCatalog.serializer(), catalog)
        }
    }
}

private suspend fun CliContext.handleShellUpsert(
    backend: CliCoreBackend,
    args: CliArguments,
    mode: UpsertEnvironmentShellMode,
    phase: String,
): CliResult {
    args.operands(1)
    val name = parseShellNameArg(args.operand(0, "name"))
    val rawKind = args.option("--kind")
    val explicitDescription = args.option("--description")

    val executable = args.option("--executable")
    val execArgs = args.values("--arg")
    val envVarsRaw = args.values("--env-var")
    val loginFlag = args.flag("--login")
    val noLoginFlag = args.flag("--no-login")

    val baseRaw = args.option("--base")
    val inlineScript = args.option("--script")
    val scriptStdin = args.flag("--script-stdin")

    if (loginFlag && noLoginFlag) cliUsage("--login and --no-login are mutually exclusive.")
    if (inlineScript != null && scriptStdin) cliUsage("--script and --script-stdin are mutually exclusive.")

    val hasDirect = executable != null || execArgs.isNotEmpty() || envVarsRaw.isNotEmpty() || loginFlag || noLoginFlag
    val hasDerived = baseRaw != null || inlineScript != null || scriptStdin

    if (hasDirect && hasDerived) {
        cliUsage(
            "Direct options (--executable, --arg, --env-var, --login, --no-login) " +
                "cannot be combined with derived options (--base, --script, --script-stdin).",
        )
    }
    if (!hasDirect && !hasDerived) {
        cliUsage("Specify either direct options (--executable ...) or derived options (--base ... --script/--script-stdin).")
    }

    val parsedKind: ShellKind? = rawKind?.let { raw ->
        try {
            EnvironmentShellResolver.parseKindWireName(raw)
        } catch (rejected: BusinessRejected) {
            cliUsage(rejected.message ?: "Invalid --kind '$raw'.")
        }
    }

    val spec: ShellLaunchSpec = if (hasDirect) {
        val execPath = executable?.trim()?.takeIf { it.isNotEmpty() }
            ?: cliUsage("Direct shells require --executable <PATH>.")
        if ('\u0000' in execPath) cliUsage("--executable must not contain NUL bytes.")
        if (execArgs.any { '\u0000' in it }) cliUsage("--arg values must not contain NUL bytes.")
        val envMap = parseShellEnvVars(envVarsRaw)
        val login = when {
            loginFlag -> true
            noLoginFlag -> false
            else -> null
        }
        try {
            ShellLaunchSpec.Direct(
                executable = execPath,
                args = execArgs,
                env = envMap,
                login = login,
            )
        } catch (failure: IllegalArgumentException) {
            cliUsage(failure.message ?: "Invalid direct shell specification.")
        }
    } else {
        val base = baseRaw?.let(::parseShellNameArg)
            ?: cliUsage("Derived shells require --base <SHELL>.")
        val script = when {
            scriptStdin -> args.stdin ?: cliUsage("--script-stdin requires standard input.")
            inlineScript != null -> inlineScript
            else -> cliUsage("Derived shells require --script <SCRIPT> or --script-stdin.")
        }
        if (script.isBlank() || '\u0000' in script) {
            cliUsage("Derived shell script must not be blank or contain NUL bytes.")
        }
        ShellLaunchSpec.Derived(base = base, script = script)
    }

    if (hasDirect && parsedKind == null) {
        cliUsage("Direct shells require --kind (sh, bash, zsh, fish, nu, powershell, cmd, python).")
    }

    return runShellCommand(phase) {
        val envId = resolveTargetEnvironmentId(backend, args.option("--env"))
        val needsCatalog = (parsedKind == null && spec is ShellLaunchSpec.Derived) ||
            (mode == UpsertEnvironmentShellMode.UpdateOnly && explicitDescription == null)
        val currentCatalog = if (needsCatalog) backend.listEnvironmentShells(envId) else null

        val resolvedKind = parsedKind ?: run {
            val baseName = (spec as ShellLaunchSpec.Derived).base
            val baseDescriptor = currentCatalog?.shells?.firstOrNull { it.name == baseName }
                ?: throw CliOperationRejected(
                    "unknown_base_shell",
                    "Base shell '$baseName' was not found on environment '${envId.value}'. Available shells: " +
                        (currentCatalog?.shells?.map { it.name }?.joinToString(", ")?.ifEmpty { "(none)" } ?: "(none)") + ".",
                )
            baseDescriptor.kind
        }
        val description = explicitDescription
            ?: if (mode == UpsertEnvironmentShellMode.UpdateOnly) {
                currentCatalog?.shells?.firstOrNull { it.name == name }?.description.orEmpty()
            } else {
                ""
            }
        val updated = backend.upsertEnvironmentShell(
            UpsertEnvironmentShellRequest(
                environmentId = envId,
                name = name,
                kind = resolvedKind,
                spec = spec,
                description = description,
                mode = mode,
            ),
        )
        cliJson(EnvironmentShellCatalog.serializer(), updated)
    }
}

private suspend inline fun runShellCommand(
    phase: String,
    block: suspend () -> CliResult,
): CliResult = try {
    block()
} catch (rejected: CliOperationRejected) {
    operationFailure(
        code = rejected.code,
        message = rejected.diagnostic,
        phase = phase,
        outcome = CliOperationOutcome.Rejected,
    )
} catch (rejected: BusinessRejected) {
    operationFailure(
        code = rejected.code.name.lowercase(),
        message = rejected.message ?: rejected.code.name,
        phase = phase,
        outcome = CliOperationOutcome.Rejected,
        status = HttpStatusCode.fromValue(rejected.code.status),
    )
} catch (failure: IllegalArgumentException) {
    val global = failure.cause as? GlobalOperationRejected ?: throw failure
    operationFailure(
        code = global.code.name.lowercase(),
        message = failure.message ?: global.code.name,
        phase = phase,
        outcome = CliOperationOutcome.Rejected,
        status = HttpStatusCode.fromValue(global.code.status),
    )
}

private suspend fun CliContext.resolveTargetEnvironmentId(
    backend: CliCoreBackend,
    rawSelector: String?,
): EnvironmentId {
    val active = backend.getEnvironments()
        .filter { !isTombstoneEnvironment(it) && it.status != EnvironmentStatus.Revoked }

    if (rawSelector != null) {
        val selector = rawSelector.trim()
        if (selector.isEmpty()) cliUsage("--env must not be blank.")
        return matchEnvironmentSelector(active, selector).environmentId
    }

    val callerAgentId = agentId
    if (callerAgentId != null) {
        val snapshot = backend.readAgentSnapshot(AgentId(callerAgentId))
        val boundId = snapshot.settings.cwd.environmentId.trim()
        if (boundId.isNotEmpty()) {
            val matched = active.firstOrNull { it.environmentId.value == boundId }
            if (matched != null) return matched.environmentId
            throw CliOperationRejected(
                "unknown_environment",
                "Bound environment '$boundId' for Agent $callerAgentId is no longer active.",
            )
        }
    }

    val online = active.filter { it.status == EnvironmentStatus.Online }
    if (online.size == 1) return online.single().environmentId
    if (online.isEmpty() && active.size == 1) return active.single().environmentId
    if (active.isEmpty()) {
        throw CliOperationRejected(
            "unknown_environment",
            "No execution environments are registered on the backend.",
        )
    }
    throw CliOperationRejected(
        "environment_required",
        "Multiple execution environments are available; specify --env <name|id>.",
    )
}

private fun matchEnvironmentSelector(
    active: List<EnvironmentDescriptor>,
    selector: String,
): EnvironmentDescriptor {
    active.firstOrNull { it.environmentId.value == selector }?.let { return it }
    val byName = active.filter { it.displayName == selector }
    return when {
        byName.isEmpty() -> throw CliOperationRejected(
            "unknown_environment",
            "Unknown execution environment '$selector'. Run `kodex environment list` to inspect available environments.",
        )
        byName.size > 1 -> throw CliOperationRejected(
            "ambiguous_environment",
            "Environment name '$selector' matches multiple environments; specify an environment ID.",
        )
        else -> byName.single()
    }
}

private fun parseShellNameArg(raw: String): String {
    val trimmed = raw.trim()
    return try {
        ShellName(trimmed).value
    } catch (_: IllegalArgumentException) {
        cliUsage("Invalid shell name '$raw': must match [A-Za-z0-9][A-Za-z0-9._-]{0,63}.")
    }
}

private fun parseShellEnvVars(values: List<String>): Map<String, String> {
    if (values.isEmpty()) return emptyMap()
    val result = linkedMapOf<String, String>()
    for (entry in values) {
        val eqIndex = entry.indexOf('=')
        if (eqIndex <= 0) cliUsage("Invalid --env-var '$entry'; expected KEY=VALUE.")
        val key = entry.substring(0, eqIndex)
        val value = entry.substring(eqIndex + 1)
        if (key.isBlank() || '\u0000' in key || '\u0000' in value) {
            cliUsage("Invalid --env-var '$entry'; key must be non-blank and values must not contain NUL bytes.")
        }
        if (key.startsWith("KODEX_", ignoreCase = true) || key.startsWith("_KODEX_", ignoreCase = true)) {
            cliUsage("Environment variable '$key' is reserved (KODEX_* / _KODEX_* cannot be overridden by a shell definition).")
        }
        result[key] = value
    }
    return result
}
