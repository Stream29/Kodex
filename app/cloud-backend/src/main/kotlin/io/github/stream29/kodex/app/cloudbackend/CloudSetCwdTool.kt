package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingFunctionToolCall
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentWorkspace
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.typedTool
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.schema.json.PropertyBuilder
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock

internal val SetCwdSpec = ResponsesApiTool(
    name = "set_cwd",
    description = "Change the Agent's working directory for subsequent tools and context scans. " +
        "Omit environment_id to stay on the current daemon. A root Agent can switch its Session to another " +
        "online kodex daemon, including for recovery when its current daemon is offline.",
    parameters = PropertyBuilder().obj {
        additionalProperties = false
        property("path") {
            required = true
            string { description = "Directory path. Use an absolute path or ~ when changing environments." }
        }
        property("environment_id") {
            string { description = "Optional ID of the target kodex daemon." }
        }
    },
)

@Serializable
private data class SetCwdArguments(
    val path: String,
    @SerialName("environment_id") val environmentId: String? = null,
)

private class SetCwdRejected(message: String) : IllegalArgumentException(message)

internal fun CloudEnvironmentRuntimeBridge.createSetCwdTool(
    state: KodexAgentState,
    storage: PostgresAgentStorage?,
    clock: Clock,
    execClient: RemoteUnifiedExecClient,
): Tool = typedTool(SetCwdSpec, { it as? PendingFunctionToolCall }) { pending ->
    fun result(success: Boolean, fields: JsonObjectBuilder.() -> Unit): StableJsonTool =
        StableJsonTool(
            callId = pending.callId,
            itemId = pending.itemId,
            name = pending.name,
            namespace = pending.namespace,
            arguments = pending.arguments,
            result = buildJsonObject(fields),
            success = success,
        )

    val arguments = try {
        Json.decodeFromJsonElement(SetCwdArguments.serializer(), pending.arguments)
    } catch (_: IllegalArgumentException) {
        return@typedTool result(false) { put("error", "Expected a string path and an optional environment_id string.") }
    }

    try {
        if (storage == null) throw SetCwdRejected("This Agent's storage does not support workspace changes.")
        val previous = storage.getWorkspace()
        val target = try {
            EnvironmentId(arguments.environmentId?.trim() ?: previous.environmentId)
        } catch (_: IllegalArgumentException) {
            throw SetCwdRejected("Invalid environment_id.")
        }
        val crossEnvironment = target.value != previous.environmentId
        val hub = currentHub() ?: throw SetCwdRejected("Environment '${target.value}' is offline.")
        val generation = hub.activeGeneration(target)
        val validation = validateDirectory(
            target.value,
            DirectoryQuery(arguments.path, if (crossEnvironment) "" else previous.cwd),
            requireAbsoluteOrHome = crossEnvironment,
        )
        val canonicalCwd = when (validation) {
            is DirectoryValidationResult.Failure -> {
                val reason = when (validation.reason) {
                    DirectoryQueryFailure.EnvironmentOffline -> "the daemon is offline"
                    DirectoryQueryFailure.EnvironmentRevoked -> "the daemon has been revoked"
                    DirectoryQueryFailure.UnknownEnvironment -> "no such daemon is registered"
                    DirectoryQueryFailure.InvalidLaunchBase -> if (crossEnvironment) {
                        "cross-environment switches require an absolute path or ~ on the target daemon"
                    } else {
                        "the current cwd cannot be used to resolve a relative path"
                    }
                    DirectoryQueryFailure.NotDirectory -> "the path does not exist or is not a directory"
                    else -> validation.reason.name
                }
                throw SetCwdRejected("Cannot use '${arguments.path}' on '${target.value}': $reason.")
            }
            is DirectoryValidationResult.Directory -> validation.path
        }

        hub.admissionLockFor(target).withLock {
            state.modify {
                currentCoroutineContext().ensureActive()
                if (hub.listEnvironments().any { it.environmentId == target && it.status == EnvironmentStatus.Revoked }) {
                    throw SetCwdRejected("Environment '${target.value}' has been revoked.")
                }
                if (currentHub() !== hub || generation == null || hub.activeGeneration(target) != generation) {
                    throw SetCwdRejected("Environment '${target.value}' disconnected or reconnected during validation. Retry set_cwd.")
                }
                withContext(NonCancellable) {
                    val updated = PostgresAgentWorkspace(target.value, canonicalCwd)
                    val committed = try {
                        storage.compareAndSetWorkspace(previous, updated, clock.now())
                    } catch (rejected: IllegalArgumentException) {
                        throw SetCwdRejected(rejected.message ?: "Workspace change rejected.")
                    }
                    if (!committed) throw SetCwdRejected("The workspace changed during validation. Retry set_cwd.")
                    if (crossEnvironment) execClient.retireEnvironment(EnvironmentId(previous.environmentId))
                }
            }
        }
        result(true) {
            put("previous_cwd", previous.cwd)
            put("cwd", canonicalCwd)
            put("previous_environment_id", previous.environmentId)
            put("environment_id", target.value)
        }
    } catch (rejected: SetCwdRejected) {
        result(false) { put("error", rejected.message) }
    }
}
