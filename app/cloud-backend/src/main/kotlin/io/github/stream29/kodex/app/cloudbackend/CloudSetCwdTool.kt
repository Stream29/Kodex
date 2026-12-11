package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdFailure
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdWorkspace
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwdResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSetCwd
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.workspace.CwdEnvironmentMatch
import io.github.stream29.kodex.env.workspace.matchCwdEnvironment
import io.github.stream29.kodex.env.workspace.parseQualifiedCwd
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.typedTool
import kotlinx.schema.json.PropertyBuilder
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
                    "Use an absolute path or ~ on the target daemon when changing environments."
            }
        }
    },
)

internal fun CloudEnvironmentRuntimeBridge.createSetCwdTool(
    state: KodexAgentState,
    clock: Clock,
    execClient: RemoteUnifiedExecClient,
): Tool = typedTool(SetCwdSpec, { it as? PendingSetCwd }) { pending ->
    var target: SetCwdWorkspace? = null
    fun result(outcome: StableSetCwdResult): StableSetCwd =
        StableSetCwd(
            callId = pending.callId,
            itemId = pending.itemId,
            target = target,
            result = outcome,
        )

    fun reject(reason: SetCwdFailure, details: String? = null): StableSetCwd = result(
        StableSetCwdResult.Failure(
            failure = reason,
            message = reason.description + details?.let { " $it" }.orEmpty(),
        ),
    )

    val cwd = parseQualifiedCwd(pending.rawCwd)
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
        result(
            StableSetCwdResult.Success(
                previous = change.previous.toSetCwdWorkspace(),
                updated = change.updated.toSetCwdWorkspace(),
            ),
        )
    } catch (rejected: WorkspaceChangeRejected) {
        reject(rejected.reason, rejected.diagnostic())
    }
}

private fun AgentCwd.toSetCwdWorkspace(): SetCwdWorkspace =
    SetCwdWorkspace(environmentId, path)
