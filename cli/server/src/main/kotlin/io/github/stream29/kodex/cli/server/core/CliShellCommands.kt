package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.isTombstoneEnvironment
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.utils.shellclient.ShellName
import io.ktor.http.HttpStatusCode

internal fun CliHandlers.registerShellCommands(backend: CliCoreBackend) {
    command(CliCommandId.ShellList) { args ->
        runShellCommand("list_shells") {
            backend.listEnvironmentShells(resolveTargetEnvironmentId(backend, args.option("--env")))
        }
    }
    command(CliCommandId.ShellRefresh) { args ->
        runShellCommand("refresh_shells") {
            backend.refreshEnvironmentShells(resolveTargetEnvironmentId(backend, args.option("--env")))
        }
    }
    command(CliCommandId.ShellAdd) { args ->
        handleShellUpsert(backend, args, UpsertEnvironmentShellMode.CreateOnly, "add_shell")
    }
    command(CliCommandId.ShellUpdate) { args ->
        handleShellUpsert(backend, args, UpsertEnvironmentShellMode.UpdateOnly, "update_shell")
    }
    command(CliCommandId.ShellRemove) { args ->
        args.operands(1)
        val name = parseShellNameArg(args.operand(0, "name"))
        runShellCommand("remove_shell") {
            val envId = resolveTargetEnvironmentId(backend, args.option("--env"))
            backend.deleteEnvironmentShell(DeleteEnvironmentShellRequest(envId, name))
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
    val base = args.option("--base")?.let(::parseShellNameArg)
    if (mode == UpsertEnvironmentShellMode.CreateOnly && base == null) {
        cliUsage("Specify --base <DIRECT_SHELL>.")
    }
    val rawEnv = args.option("--env")?.also { if (it.isBlank()) cliUsage("--env must not be blank.") }
    val description = args.option("--description")
    if (mode == UpsertEnvironmentShellMode.UpdateOnly &&
        base == null &&
        args.option("--script") == null &&
        !args.hasFile &&
        description == null
    ) {
        cliUsage("Specify --base, --script, --file or --description.")
    }
    val script = args.textInput("--script", required = mode == UpsertEnvironmentShellMode.CreateOnly)
    if (script != null && (script.isBlank() || '\u0000' in script)) {
        cliUsage("Derived shell script must not be blank or contain NUL bytes.")
    }
    return runShellCommand(phase) {
        val envId = resolveTargetEnvironmentId(backend, rawEnv)
        backend.upsertEnvironmentShell(
            environmentId = envId,
            name = name,
            mode = mode,
            base = base,
            script = script,
            description = description,
        )
    }
}

private suspend fun runShellCommand(
    phase: String,
    block: suspend () -> EnvironmentShellCatalog,
): CliResult = try {
    cliJson(EnvironmentShellCatalog.serializer(), block())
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
    val environments = backend.getEnvironments()
    if (rawSelector != null) {
        if (rawSelector.isBlank()) cliUsage("--env must not be blank.")
        return resolveEnvironmentByName(environments, rawSelector).environmentId
    }

    val active = environments
        .filter { !isTombstoneEnvironment(it) && it.status != EnvironmentStatus.Revoked }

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
        "Multiple execution environments are available; specify --env <env_name>.",
    )
}

private fun parseShellNameArg(raw: String): String {
    val trimmed = raw.trim()
    return try {
        ShellName(trimmed).value
    } catch (_: IllegalArgumentException) {
        cliUsage("Invalid shell name '$raw': must match [A-Za-z0-9][A-Za-z0-9._-]{0,63}.")
    }
}
