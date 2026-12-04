package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdFailure
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdWorkspace
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingFunctionToolCall
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentWorkspace
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.workspace.CwdEnvironmentMatch
import io.github.stream29.kodex.env.workspace.matchCwdEnvironment
import io.github.stream29.kodex.env.workspace.parseQualifiedCwd
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.typedTool
import kotlinx.schema.json.PropertyBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock

internal val SetCwdSpec = ResponsesApiTool(
    name = "set_cwd",
    description = "Use `set_cwd` to change the working directory, the execution environment, or both, but only with the user's consent.",
    parameters = PropertyBuilder().obj {
        additionalProperties = false
        property("cwd") {
            required = true
            string {
                description = "User-requested or user-approved persistent working directory, in the form " +
                    "<env_name>:<path> (for example, win11:C:\\repo). Use the exact registered environment name. " +
                    "Only a root Agent can change environments; use an absolute path or ~ on the target daemon."
            }
        }
    },
)

internal fun CloudEnvironmentRuntimeBridge.createSetCwdTool(
    state: KodexAgentState,
    clock: Clock,
    execClient: RemoteUnifiedExecClient,
): Tool = typedTool(SetCwdSpec, { it as? PendingFunctionToolCall }) { pending ->
    var target: SetCwdWorkspace? = null
    fun result(success: Boolean, fields: JsonObjectBuilder.() -> Unit): StableJsonTool =
        StableJsonTool(
            callId = pending.callId,
            itemId = pending.itemId,
            name = pending.name,
            namespace = pending.namespace,
            arguments = buildJsonObject { target?.let { put("target", it.toJson()) } },
            result = buildJsonObject(fields),
            success = success,
        )

    fun reject(reason: SetCwdFailure) = result(false) {
        put("error_code", reason.name)
        put("error", reason.description)
    }

    val args = pending.arguments as? JsonObject
    val cwd = (args?.get("cwd") as? JsonPrimitive)
        ?.takeIf { args.keys == setOf("cwd") && it.isString }
        ?.content?.let(::parseQualifiedCwd)
        ?: return@typedTool reject(SetCwdFailure.InvalidSyntax)

    try {
        val expected = state.captureWorkspace()
        val hub = currentHub() ?: return@typedTool reject(SetCwdFailure.Offline)
        val id = when (val match = hub.listEnvironments().matchCwdEnvironment(cwd.environmentName, EnvironmentDescriptor::displayName)) {
            CwdEnvironmentMatch.Unknown -> return@typedTool reject(SetCwdFailure.UnknownEnvironment)
            CwdEnvironmentMatch.Ambiguous -> return@typedTool reject(SetCwdFailure.AmbiguousEnvironment)
            is CwdEnvironmentMatch.Unique -> match.environment.environmentId
        }
        target = SetCwdWorkspace(id.value, cwd.path)
        val change = changeWorkspace(state, expected, cwd.path, id, clock, hub, execClient::retireEnvironment)
        result(true) {
            put("previous_workspace", change.previous.recordReference())
            put("workspace", change.updated.recordReference())
        }
    } catch (rejected: WorkspaceChangeRejected) {
        reject(rejected.reason)
    }
}

private fun PostgresAgentWorkspace.recordReference(): JsonObject = SetCwdWorkspace(environmentId, cwd).toJson()
