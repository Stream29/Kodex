package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.isTombstoneEnvironment
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.utils.shellclient.ShellName
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

internal fun CliHandlers.registerShellCommands(backend: CliCoreBackend) {
    command(CliCommandId.ScriptList) { args ->
        args.runShellCommand(backend, "script_list", backend::listEnvironmentShells)
    }
    command(CliCommandId.ScriptRefresh) { args ->
        args.runShellCommand(backend, "script_refresh") { envId ->
            backend.refreshEnvironmentShells(envId, args.writeScope)
        }
    }
    command(CliCommandId.ScriptAdd) { args ->
        handleShellUpsert(backend, args, UpsertEnvironmentShellMode.CreateOnly, "script_add")
    }
    command(CliCommandId.ScriptUpdate) { args ->
        handleShellUpsert(backend, args, UpsertEnvironmentShellMode.UpdateOnly, "script_update")
    }
    command(CliCommandId.ScriptRemove) { args ->
        val name = parseShellNameArg(args.positionals.single())
        args.runShellCommand(backend, "script_remove") { envId ->
            backend.deleteEnvironmentShell(DeleteEnvironmentShellRequest(envId, name, args.writeScope))
        }
    }
}

private suspend fun handleShellUpsert(
    backend: CliCoreBackend,
    args: CliArguments,
    mode: UpsertEnvironmentShellMode,
    phase: String,
): CliResult {
    val name = parseShellNameArg(args.positionals.single())
    val base = args.option("--base")?.let(::parseShellNameArg)
    if (args.option("--env")?.isBlank() == true) cliUsage("--env must not be blank.")
    val description = args.option("--description")
    val script = if (mode == UpsertEnvironmentShellMode.CreateOnly) {
        checkNotNull(args.textInput("--script"))
    } else {
        args.textInput("--script")
    }
    if (script != null && (script.isBlank() || '\u0000' in script)) {
        cliUsage("Custom script must not be blank or contain NUL bytes.")
    }
    return args.runShellCommand(backend, phase) { envId ->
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

private suspend fun CliArguments.runShellCommand(
    backend: CliCoreBackend,
    phase: String,
    block: suspend (EnvironmentId) -> EnvironmentShellCatalog,
): CliResult = try {
    withCliRejections {
        val target = resolveTargetEnvironment(backend)
        val catalog = block(target.environmentId)
        cliOperationSuccess(catalog.toCliJson(target.owner.cliOwner()))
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
        code = rejected.code.cliOperationErrorCode(),
        message = rejected.message ?: rejected.code.name,
        phase = phase,
        outcome = rejected.effect.toCliOperationOutcome(),
        status = HttpStatusCode.fromValue(rejected.code.status),
    )
} catch (failure: IllegalArgumentException) {
    val global = failure.cause as? GlobalOperationRejected ?: throw failure
    operationFailure(
        code = global.code.cliOperationErrorCode(),
        message = failure.message ?: global.code.name,
        phase = phase,
        outcome = CliOperationOutcome.Rejected,
        status = HttpStatusCode.fromValue(global.code.status),
    )
}

private suspend fun CliArguments.resolveTargetEnvironment(backend: CliCoreBackend): EnvironmentDescriptor {
    val environments = backend.getEnvironments()
    val rawSelector = option("--env")
    if (rawSelector != null) {
        if (rawSelector.isBlank()) cliUsage("--env must not be blank.")
        return resolveEnvironmentByName(environments, rawSelector)
    }

    val active = environments
        .filter { !isTombstoneEnvironment(it) && it.status != EnvironmentStatus.Revoked }

    val callerAgentId = target
    if (callerAgentId != null) {
        val snapshot = backend.readAgentSnapshot(callerAgentId)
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

private fun EnvironmentShellCatalog.toCliJson(owner: String): JsonObject {
    val encoded = CliJson.encodeToJsonElement(EnvironmentShellCatalog.serializer(), this).jsonObject
    return buildJsonObject {
        for ((key, value) in encoded) {
            when (key) {
                "defaultShell" -> put("defaultInterpreter", value)
                "shells" -> put("interpreters", JsonArray(shells.map { it.toCliJson() }))
                else -> put(key, value)
            }
        }
    }.withOwner(owner)
}

private fun EnvironmentShellDescriptor.toCliJson(): JsonObject {
    val encoded = CliJson.encodeToJsonElement(EnvironmentShellDescriptor.serializer(), this).jsonObject
    return buildJsonObject {
        for ((key, value) in encoded) {
            if (key == "spec") put("spec", spec.toCliJson()) else put(key, value)
        }
    }
}

private fun EnvironmentShellSpec.toCliJson(): JsonObject {
    val encoded = CliJson.encodeToJsonElement(EnvironmentShellSpec.serializer(), this).jsonObject
    val projectedType = when (this) {
        is EnvironmentShellSpec.Direct -> "built_in"
        is EnvironmentShellSpec.Derived -> "custom_script"
    }
    return buildJsonObject {
        for ((key, value) in encoded) {
            if (key == "type") put("type", JsonPrimitive(projectedType)) else put(key, value)
        }
    }
}

private fun parseShellNameArg(raw: String): String {
    val trimmed = raw.trim()
    return try {
        ShellName(trimmed).value
    } catch (_: IllegalArgumentException) {
        cliUsage("Invalid script name '$raw': must match [A-Za-z0-9][A-Za-z0-9._-]{0,63}.")
    }
}
