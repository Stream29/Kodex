package io.github.stream29.kodex.app.webrenderersmoke

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.runnerChangeOrNull
import io.github.stream29.kodex.agentturn.contract.workspaceOrNull
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import kotlin.time.Clock
import kotlin.time.Instant

internal fun emptyControlsSnapshot(): ControlsSnapshot = ControlsSnapshot(version = 0L, commands = emptyList())

internal fun activeTestTurnState(phase: TurnPhase = TurnPhase.Running): TurnState.Active =
    TurnState.Active(TurnLeaseId("test-lease"), TurnClock(1), phase)

internal suspend fun InMemoryKodexAgentStorage.commit(
    commit: AgentCommit,
    timestamp: Instant = Clock.System.now(),
): Int {
    val frontier = currentMainTrackFrontier()
    return commitIfAt(
        revertClock = frontier.revertClock,
        turnClock = frontier.turnClock,
        mainTrackIndex = frontier.mainTrackIndex.takeIf { it >= 0 },
        commits = listOf(commit),
        timestamp = timestamp,
    )
}

internal suspend fun InMemoryKodexAgentStorage.revert(untilExclusive: Int) {
    val frontier = currentMainTrackFrontier()
    revertTo(frontier.revertClock, frontier.turnClock, untilExclusive - 1)
}

internal fun ExecutionRunnerTarget.toProviderConfig(current: AgentProviderConfig): AgentProviderConfig = when (this) {
    is ExecutionRunnerTarget.Responses -> AgentProviderConfig.Responses(
        providerId = providerId ?: (current as? AgentProviderConfig.Responses)?.providerId ?: "default-provider",
        model = model,
        reasoningEffort = reasoning.effort,
        serviceTier = serviceTier,
    )
    is ExecutionRunnerTarget.Acp -> AgentProviderConfig.Acp(
        clientConfigId = clientConfigId,
        configOverrides = configOverrides,
    )
}

internal fun KodexAgentSettings.applyTestExecutionIntent(
    intent: ExecutionConfigurationIntent,
    catalogs: List<ProviderCatalogEntry> = emptyList(),
    defaultProviderId: String? = catalogs.firstOrNull { ProviderCapability.Llm in it.provider.capabilities }?.provider?.id,
): KodexAgentSettings {
    val workspace = intent.workspaceOrNull()?.let { cwd.copy(environmentId = it.environmentId ?: cwd.environmentId, path = it.path) } ?: cwd
    val next = when (val change = intent.runnerChangeOrNull()) {
        null -> runner
        is ExecutionRunnerTarget -> AgentRunnerSettings.fresh(change.toProviderConfig(runner.providerConfig))
        is ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch -> {
            val current = runner as? AgentRunnerSettings.Responses
            val old = current?.providerConfig
            val id = requireNotNull(change.providerId ?: old?.providerId ?: defaultProviderId) { "No Responses provider." }
            val entry = requireNotNull(catalogs.firstOrNull { it.provider.id == id }) { "Missing catalog for $id." }
            val selected = requireNotNull(entry.chooseResponses(
                old?.toSelection(), change.model, change.reasoningEffort, change.serviceTier,
            )) { "Unsupported Responses configuration for $id." }.bind(id)
            change.applyTo(current ?: AgentRunnerSettings.Responses(selected)).copy(providerConfig = selected)
        }
        is ExecutionConfigurationIntent.RunnerPatch.AcpOptions -> change.applyTo(runner as AgentRunnerSettings.Acp)
    }
    return copy(cwd = workspace, runner = next)
}
