package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.isTombstoneEnvironment
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.utils.shellclient.ShellName
import io.ktor.http.HttpStatusCode

internal fun CliHandlers.registerShellCommands(backend: CliCoreBackend) {
    command(CliCommandId.ShellList) { args ->
        runShellCommand(backend, args.option("--env"), "list_shells", backend::listEnvironmentShells)
    }
    command(CliCommandId.ShellRefresh) { args ->
        runShellCommand(backend, args.option("--env"), "refresh_shells") { envId ->
            backend.refreshEnvironmentShells(envId, args.writeScope)
        }
    }
    command(CliCommandId.ShellAdd) { args ->
        handleShellUpsert(backend, args, UpsertEnvironmentShellMode.CreateOnly, "add_shell")
    }
    command(CliCommandId.ShellUpdate) { args ->
        handleShellUpsert(backend, args, UpsertEnvironmentShellMode.UpdateOnly, "update_shell")
    }
    command(CliCommandId.ShellRemove) { args ->
        val name = parseShellNameArg(args.positionals.single())
        runShellCommand(backend, args.option("--env"), "remove_shell") { envId ->
            backend.deleteEnvironmentShell(DeleteEnvironmentShellRequest(envId, name, args.writeScope))
        }
    }
}

private suspend fun CliContext.handleShellUpsert(
    backend: CliCoreBackend,
    args: CliArguments,
    mode: UpsertEnvironmentShellMode,
    phase: String,
): CliResult {
    val name = parseShellNameArg(args.positionals.single())
    val base = args.option("--base")?.let(::parseShellNameArg)
    val rawEnv = args.option("--env")?.also { if (it.isBlank()) cliUsage("--env must not be blank.") }
    val description = args.option("--description")
    val script = if (mode == UpsertEnvironmentShellMode.CreateOnly) {
        checkNotNull(args.textInput("--script"))
    } else {
        args.textInput("--script")
    }
    if (script != null && (script.isBlank() || '\u0000' in script)) {
        cliUsage("Derived shell script must not be blank or contain NUL bytes.")
    }
    return runShellCommand(backend, rawEnv, phase) { envId ->
        backend.upsertEnvironmentShell(
            environmentId = envId,
            name = name,
            mode = mode,
            base = base,
            script = script,
            description = description,
            scope = args.writeScope,
        )
    }
}

private suspend fun CliContext.runShellCommand(
    backend: CliCoreBackend,
    rawSelector: String?,
    phase: String,
    block: suspend (EnvironmentId) -> EnvironmentShellCatalog,
): CliResult = try {
    withCliRejections {
        val target = resolveTargetEnvironment(backend, rawSelector)
        val catalog = block(target.environmentId)
        cliJson(CliJson.encodeToJsonElement(EnvironmentShellCatalog.serializer(), catalog).withOwner(target.owner.cliOwner()))
    }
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

private suspend fun CliContext.resolveTargetEnvironment(
    backend: CliCoreBackend,
    rawSelector: String?,
): EnvironmentDescriptor {
    val environments = backend.getEnvironments()
    if (rawSelector != null) {
        if (rawSelector.isBlank()) cliUsage("--env must not be blank.")
        return resolveEnvironmentByName(environments, rawSelector)
    }

    val active = environments
        .filter { !isTombstoneEnvironment(it) && it.status != EnvironmentStatus.Revoked }

    val callerAgentId = agentId
    if (callerAgentId != null) {
        val snapshot = backend.readAgentSnapshot(AgentId(callerAgentId))
        val boundId = snapshot.settings.cwd.environmentId.trim()
        if (boundId.isNotEmpty()) {
            val matched = active.firstOrNull { it.environmentId.value == boundId }
            if (matched != null) return matched
            throw CliOperationRejected(
                "unknown_environment",
                "Bound environment '$boundId' for Agent $callerAgentId is no longer active.",
            )
        }
    }

    val online = active.filter { it.status == EnvironmentStatus.Online }
    if (online.size == 1) return online.single()
    if (online.isEmpty() && active.size == 1) return active.single()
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
