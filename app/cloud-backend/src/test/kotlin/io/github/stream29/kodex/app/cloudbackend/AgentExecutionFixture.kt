package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.env.protocol.EnvironmentId

internal fun fixtureInvocation(agentId: AgentId): String = "fixture-invocation-${agentId.value}"

internal fun EnvironmentConnectionHub.fixtureTerminalClient(
    agentId: AgentId,
    storage: KodexAgentStorage,
): RemoteSpawnTerminalClient = RemoteSpawnTerminalClient(
    targetProvider = {
        val cwd = (storage as? PostgresAgentStorage)?.getWorkspace()
            ?: storage.getSettingsAt(storage.latestIndex()).cwd
        val environment = EnvironmentId(cwd.environmentId)
        RemoteWorkspaceTarget(
            environment, cwd.path,
            RemoteEnvironmentExecutionGateway(this, environment, agentId, invocationId = fixtureInvocation(agentId)),
        )
    },
    terminalStoreProvider = { terminalStore },
)
